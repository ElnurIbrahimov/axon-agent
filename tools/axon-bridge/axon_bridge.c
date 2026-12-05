/*
 * axon-bridge: Axon's helper inside Termux.
 *
 * Axon sends Termux commands through Termux's RUN_COMMAND intent: a few hundred milliseconds a
 * call, 100K of output at most, nothing until the end. This helper, started once through that
 * same intent, listens on 127.0.0.1 and runs commands on request, streaming their output.
 *
 * Trust: the port and a 32-byte token reach the helper on stdin (never argv, never disk). A client
 * proves it knows the token (HMAC over both sides' nonces) before anything else is read, and the
 * helper proves it back, so Axon never sends a command to a squatter on the port. One
 * unauthenticated connection at a time; a bad proof closes it.
 *
 * Runs: each command runs in its own session (setsid), stdin /dev/null, stdout and stderr into
 * ~/.axon/runs/<run>/{out,err}, the same layout the RUN_COMMAND path keeps, so a run survives the
 * helper and the reconciler and exec_job_read work on it either way. The helper streams those files
 * while the client is attached; DETACH (or a lost client) leaves the run going, and its end then
 * fires the command's on-done script.
 *
 * Frames: u32 length (of what follows) | u8 type | u32 id | payload. Big-endian.
 *
 *   axon-bridge               serve; reads "PORT TOKENHEX\n" from stdin
 *   axon-bridge --self-test   check SHA-256, HMAC and framing against vectors.inc
 *   axon-bridge --version
 */
#define _GNU_SOURCE
#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <netinet/in.h>
#include <poll.h>
#include <signal.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#define AXB_PROTO 1
#define AXB_NAME "axon-bridge"

enum {
    F_HELLO = 1, F_AUTH = 2, F_AUTH_OK = 3, F_PING = 4, F_PONG = 5,
    F_EXEC = 10, F_STARTED = 11, F_OUT = 12, F_ERR = 13, F_EXIT = 14,
    F_SIGNAL = 15, F_DETACH = 16, F_DETACHED = 17, F_ERROR = 18
};

#define MAX_PAYLOAD (1u << 20)
#define MAX_RUNS 32
#define MAX_ARGS 256
#define CHUNK 65536
#define IDLE_EXIT_S (30 * 60)
#define AUTH_DEADLINE_S 5

/* ---------------------------------------------------------------- SHA-256 / HMAC */

typedef struct {
    uint32_t h[8];
    uint64_t len;
    uint8_t buf[64];
    size_t n;
} sha256_t;

static const uint32_t K256[64] = {
    0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
    0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
    0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
    0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
    0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
    0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
    0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
    0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2,
};

#define ROR(x, n) (((x) >> (n)) | ((x) << (32 - (n))))

static void sha256_block(sha256_t *s, const uint8_t *p) {
    uint32_t w[64], a, b, c, d, e, f, g, h;
    int i;
    for (i = 0; i < 16; i++)
        w[i] = (uint32_t)p[4 * i] << 24 | (uint32_t)p[4 * i + 1] << 16 | (uint32_t)p[4 * i + 2] << 8 | p[4 * i + 3];
    for (i = 16; i < 64; i++) {
        uint32_t s0 = ROR(w[i - 15], 7) ^ ROR(w[i - 15], 18) ^ (w[i - 15] >> 3);
        uint32_t s1 = ROR(w[i - 2], 17) ^ ROR(w[i - 2], 19) ^ (w[i - 2] >> 10);
        w[i] = w[i - 16] + s0 + w[i - 7] + s1;
    }
    a = s->h[0]; b = s->h[1]; c = s->h[2]; d = s->h[3];
    e = s->h[4]; f = s->h[5]; g = s->h[6]; h = s->h[7];
    for (i = 0; i < 64; i++) {
        uint32_t S1 = ROR(e, 6) ^ ROR(e, 11) ^ ROR(e, 25);
        uint32_t ch = (e & f) ^ (~e & g);
        uint32_t t1 = h + S1 + ch + K256[i] + w[i];
        uint32_t S0 = ROR(a, 2) ^ ROR(a, 13) ^ ROR(a, 22);
        uint32_t mj = (a & b) ^ (a & c) ^ (b & c);
        uint32_t t2 = S0 + mj;
        h = g; g = f; f = e; e = d + t1; d = c; c = b; b = a; a = t1 + t2;
    }
    s->h[0] += a; s->h[1] += b; s->h[2] += c; s->h[3] += d;
    s->h[4] += e; s->h[5] += f; s->h[6] += g; s->h[7] += h;
}

static void sha256_init(sha256_t *s) {
    static const uint32_t H0[8] = {
        0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a, 0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19,
    };
    memcpy(s->h, H0, sizeof H0);
    s->len = 0;
    s->n = 0;
}

static void sha256_update(sha256_t *s, const void *data, size_t len) {
    const uint8_t *p = data;
    s->len += len;
    while (len) {
        size_t k = 64 - s->n;
        if (k > len) k = len;
        memcpy(s->buf + s->n, p, k);
        s->n += k; p += k; len -= k;
        if (s->n == 64) { sha256_block(s, s->buf); s->n = 0; }
    }
}

static void sha256_final(sha256_t *s, uint8_t out[32]) {
    uint64_t bits = s->len * 8;
    uint8_t pad = 0x80, zero = 0, L[8];
    int i;
    sha256_update(s, &pad, 1);
    while (s->n != 56) sha256_update(s, &zero, 1);
    for (i = 0; i < 8; i++) L[i] = (uint8_t)(bits >> (56 - 8 * i));
    sha256_update(s, L, 8);
    for (i = 0; i < 8; i++) {
        out[4 * i] = (uint8_t)(s->h[i] >> 24); out[4 * i + 1] = (uint8_t)(s->h[i] >> 16);
        out[4 * i + 2] = (uint8_t)(s->h[i] >> 8); out[4 * i + 3] = (uint8_t)s->h[i];
    }
}

static void hmac_sha256(const uint8_t *key, size_t klen, const uint8_t *msg, size_t mlen, uint8_t out[32]) {
    uint8_t k0[64], pad[64], inner[32];
    sha256_t s;
    int i;
    memset(k0, 0, sizeof k0);
    if (klen > 64) { sha256_init(&s); sha256_update(&s, key, klen); sha256_final(&s, k0); }
    else memcpy(k0, key, klen);
    for (i = 0; i < 64; i++) pad[i] = k0[i] ^ 0x36;
    sha256_init(&s); sha256_update(&s, pad, 64); sha256_update(&s, msg, mlen); sha256_final(&s, inner);
    for (i = 0; i < 64; i++) pad[i] = k0[i] ^ 0x5c;
    sha256_init(&s); sha256_update(&s, pad, 64); sha256_update(&s, inner, 32); sha256_final(&s, out);
}

static int ct_equal(const uint8_t *a, const uint8_t *b, size_t n) {
    uint8_t d = 0;
    size_t i;
    for (i = 0; i < n; i++) d |= a[i] ^ b[i];
    return d == 0;
}

static void to_hex(const uint8_t *in, size_t n, char *out) {
    static const char *x = "0123456789abcdef";
    size_t i;
    for (i = 0; i < n; i++) { out[2 * i] = x[in[i] >> 4]; out[2 * i + 1] = x[in[i] & 15]; }
    out[2 * n] = 0;
}

static int from_hex(const char *in, uint8_t *out, size_t max) {
    size_t n = strlen(in), i;
    if (n % 2 || n / 2 > max) return -1;
    for (i = 0; i < n / 2; i++) {
        unsigned v;
        if (sscanf(in + 2 * i, "%2x", &v) != 1) return -1;
        out[i] = (uint8_t)v;
    }
    return (int)(n / 2);
}

/* ---------------------------------------------------------------- framing */

static void put32(uint8_t *p, uint32_t v) {
    p[0] = (uint8_t)(v >> 24); p[1] = (uint8_t)(v >> 16); p[2] = (uint8_t)(v >> 8); p[3] = (uint8_t)v;
}

static uint32_t get32(const uint8_t *p) {
    return (uint32_t)p[0] << 24 | (uint32_t)p[1] << 16 | (uint32_t)p[2] << 8 | p[3];
}

/* The 9-byte header of a frame with [n] payload bytes. */
static void frame_header(uint8_t h[9], uint8_t type, uint32_t id, size_t n) {
    put32(h, (uint32_t)(5 + n));
    h[4] = type;
    put32(h + 5, id);
}

static int write_all(int fd, const void *buf, size_t n) {
    const uint8_t *p = buf;
    while (n) {
        ssize_t w = send(fd, p, n, MSG_NOSIGNAL);
        if (w < 0 && errno == ENOTSOCK) w = write(fd, p, n);
        if (w < 0) { if (errno == EINTR) continue; return -1; }
        p += w; n -= (size_t)w;
    }
    return 0;
}

static int send_frame(int fd, uint8_t type, uint32_t id, const void *payload, size_t n) {
    uint8_t h[9];
    if (fd < 0) return -1;
    frame_header(h, type, id, n);
    if (write_all(fd, h, 9) < 0) return -1;
    if (n && write_all(fd, payload, n) < 0) return -1;
    return 0;
}

/* ---------------------------------------------------------------- state */

typedef struct {
    int used;
    char run_id[65];
    char dir[PATH_MAX];
    char *on_done;
    uint32_t frame_id;
    pid_t pid;
    int out_fd, err_fd; /* read ends while attached, else -1 */
    int attached;
    int ephemeral; /* leave no files once the client has the output */
} run_t;

typedef struct {
    int fd;
    int authed;
    uint8_t nonce[32];
    time_t deadline;
    uint8_t *buf;
    size_t len;
} conn_t;

static run_t runs[MAX_RUNS];
static conn_t client = { -1, 0, {0}, 0, NULL, 0 };
static conn_t pending = { -1, 0, {0}, 0, NULL, 0 };
static uint8_t token[32];
static char home[PATH_MAX];
static char exe_sha[65];
static time_t last_activity;
static volatile sig_atomic_t stop_flag = 0;
static FILE *logf_ = NULL;

static void logmsg(const char *fmt, ...) {
    va_list ap;
    if (!logf_) return;
    va_start(ap, fmt);
    fprintf(logf_, "[%ld] ", (long)time(NULL));
    vfprintf(logf_, fmt, ap);
    fputc('\n', logf_);
    fflush(logf_);
    va_end(ap);
}

static void on_stop(int sig) { (void)sig; stop_flag = 1; }
static void on_child(int sig) { (void)sig; }

static int random_bytes(uint8_t *out, size_t n) {
    int fd = open("/dev/urandom", O_RDONLY | O_CLOEXEC);
    size_t got = 0;
    if (fd < 0) return -1;
    while (got < n) {
        ssize_t r = read(fd, out + got, n - got);
        if (r <= 0) { if (r < 0 && errno == EINTR) continue; close(fd); return -1; }
        got += (size_t)r;
    }
    close(fd);
    return 0;
}

static int mkdirs(const char *path) {
    char tmp[PATH_MAX];
    size_t i, n = strlen(path);
    if (n >= sizeof tmp) return -1;
    memcpy(tmp, path, n + 1);
    for (i = 1; i < n; i++) {
        if (tmp[i] == '/') {
            tmp[i] = 0;
            if (mkdir(tmp, 0700) < 0 && errno != EEXIST) return -1;
            tmp[i] = '/';
        }
    }
    if (mkdir(tmp, 0700) < 0 && errno != EEXIST) return -1;
    return 0;
}

static void write_file(const char *dir, const char *name, const char *text) {
    char p[PATH_MAX];
    int fd;
    snprintf(p, sizeof p, "%s/%s", dir, name);
    fd = open(p, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
    if (fd < 0) return;
    if (write(fd, text, strlen(text)) < 0) logmsg("write %s: %s", p, strerror(errno));
    close(fd);
}

static int file_exists(const char *dir, const char *name) {
    char p[PATH_MAX];
    snprintf(p, sizeof p, "%s/%s", dir, name);
    return access(p, F_OK) == 0;
}

/* Field 22 of /proc/<pid>/stat: the process's start time, its identity together with the pid. */
static int start_time_of(pid_t pid, char *out, size_t n) {
    char p[64], buf[1024], *s, *tok, *save = NULL;
    int fd, i;
    ssize_t r;
    snprintf(p, sizeof p, "/proc/%d/stat", (int)pid);
    fd = open(p, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return -1;
    r = read(fd, buf, sizeof buf - 1);
    close(fd);
    if (r <= 0) return -1;
    buf[r] = 0;
    s = strrchr(buf, ')');
    if (!s) return -1;
    tok = strtok_r(s + 1, " ", &save); /* field 3 */
    for (i = 3; tok && i < 22; i++) tok = strtok_r(NULL, " ", &save);
    if (!tok) return -1;
    snprintf(out, n, "%s", tok);
    return 0;
}

static int valid_run_id(const char *s) {
    size_t n = strlen(s), i;
    if (n == 0 || n > 64) return 0;
    for (i = 0; i < n; i++) {
        char c = s[i];
        if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_' || c == '-')) return 0;
    }
    return 1;
}

static int live_runs(void) {
    int i, n = 0;
    for (i = 0; i < MAX_RUNS; i++) if (runs[i].used) n++;
    return n;
}

static int attached_runs(void) {
    int i, n = 0;
    for (i = 0; i < MAX_RUNS; i++) if (runs[i].used && runs[i].attached) n++;
    return n;
}

static run_t *find_run(const char *run_id) {
    int i;
    for (i = 0; i < MAX_RUNS; i++) if (runs[i].used && strcmp(runs[i].run_id, run_id) == 0) return &runs[i];
    return NULL;
}

static void close_reads(run_t *r) {
    if (r->out_fd >= 0) close(r->out_fd);
    if (r->err_fd >= 0) close(r->err_fd);
    r->out_fd = r->err_fd = -1;
}

/* Stop streaming a run; it keeps going and its end fires its on-done script. */
static void detach_run(run_t *r) {
    if (!r->attached) return;
    r->attached = 0;
    close_reads(r);
    write_file(r->dir, "detached", "");
}

static void drop_conn(conn_t *c) {
    if (c->fd >= 0) close(c->fd);
    c->fd = -1;
    c->authed = 0;
    c->len = 0;
}

static void drop_client(void) {
    int i;
    if (client.fd < 0) return;
    logmsg("client gone");
    drop_conn(&client);
    for (i = 0; i < MAX_RUNS; i++) if (runs[i].used) detach_run(&runs[i]);
}

/* Send what the run's files gained since the last look. [all] reads to the end (after exit). */
static void pump(run_t *r, int all) {
    static uint8_t buf[CHUNK];
    int k;
    for (k = 0; k < 2; k++) {
        int fd = k == 0 ? r->out_fd : r->err_fd;
        int rounds = 0;
        if (fd < 0) continue;
        for (;;) {
            ssize_t n = read(fd, buf, sizeof buf);
            if (n <= 0) break;
            if (client.fd >= 0 && client.authed &&
                send_frame(client.fd, k == 0 ? F_OUT : F_ERR, r->frame_id, buf, (size_t)n) < 0) {
                drop_client();
                return;
            }
            if (!all && ++rounds >= 4) break; /* keep the loop responsive */
        }
    }
}

static void spawn_on_done(run_t *r, int code) {
    pid_t p;
    char ec[16];
    if (!r->on_done || !*r->on_done) return;
    snprintf(ec, sizeof ec, "%d", code);
    p = fork();
    if (p == 0) {
        char script[8192];
        int fd;
        setsid();
        signal(SIGPIPE, SIG_DFL);
        fd = open("/dev/null", O_RDWR);
        if (fd >= 0) { dup2(fd, 0); dup2(fd, 1); dup2(fd, 2); }
        snprintf(script, sizeof script, "ec=\"$1\"; %s", r->on_done);
        execl("/data/data/com.termux/files/usr/bin/bash", "bash", "-c", script, "axon", ec, (char *)NULL);
        execl("/bin/sh", "sh", "-c", script, "axon", ec, (char *)NULL);
        _exit(127);
    }
}

static void remove_run_dir(const char *dir) {
    static const char *names[] = { "out", "err", "pgid", "start", "exit", "detached" };
    char p[PATH_MAX];
    size_t i;
    for (i = 0; i < sizeof names / sizeof names[0]; i++) {
        snprintf(p, sizeof p, "%s/%s", dir, names[i]);
        unlink(p);
    }
    rmdir(dir);
}

static void finish_run(run_t *r, int status) {
    int code = WIFEXITED(status) ? WEXITSTATUS(status) : WIFSIGNALED(status) ? 128 + WTERMSIG(status) : -1;
    char text[16];
    if (!file_exists(r->dir, "exit")) {
        snprintf(text, sizeof text, "%d\n", code);
        write_file(r->dir, "exit", text);
    }
    if (r->attached) {
        uint8_t p[4];
        pump(r, 1);
        put32(p, (uint32_t)code);
        if (client.fd >= 0 && send_frame(client.fd, F_EXIT, r->frame_id, p, 4) < 0) drop_client();
        else if (r->ephemeral) remove_run_dir(r->dir);
    } else {
        spawn_on_done(r, code);
    }
    logmsg("run %s ended %d", r->run_id, code);
    close_reads(r);
    free(r->on_done);
    memset(r, 0, sizeof *r);
    r->out_fd = r->err_fd = -1;
}

static void reap(void) {
    for (;;) {
        int status, i;
        pid_t p = waitpid(-1, &status, WNOHANG);
        if (p <= 0) return;
        for (i = 0; i < MAX_RUNS; i++) {
            if (runs[i].used && runs[i].pid == p) { finish_run(&runs[i], status); break; }
        }
    }
}

/* ---------------------------------------------------------------- requests */

static void reply_error(uint32_t id, const char *msg) {
    if (send_frame(client.fd, F_ERROR, id, msg, strlen(msg)) < 0) drop_client();
}

/* u32 count, then count x (u32 length + bytes). Strings come back NUL-terminated in [mem]. */
static int parse_strings(const uint8_t *p, size_t n, char **out, int max, char **mem) {
    uint32_t count, i;
    size_t off = 4, total = 0;
    char *m;
    if (n < 4) return -1;
    count = get32(p);
    if (count == 0 || count > (uint32_t)max) return -1;
    for (i = 0; i < count; i++) {
        uint32_t len;
        if (off + 4 > n) return -1;
        len = get32(p + off);
        off += 4;
        if (len > n - off) return -1;
        off += len;
        total += len + 1;
    }
    if (off != n) return -1;
    m = malloc(total ? total : 1);
    if (!m) return -1;
    *mem = m;
    off = 4;
    for (i = 0; i < count; i++) {
        uint32_t len = get32(p + off);
        off += 4;
        memcpy(m, p + off, len);
        m[len] = 0;
        if (memchr(m, 0, len)) { free(*mem); *mem = NULL; return -1; }
        out[i] = m;
        m += len + 1;
        off += len;
    }
    return (int)count;
}

/*
 * EXEC: [run_id, workdir, on_done, flags, argv0, argv1, ...]. Answers STARTED (u32 pid) or ERROR.
 * flags: "e" = ephemeral (incognito, internal calls): the run's folder goes once its end is sent.
 */
static void handle_exec(uint32_t id, const uint8_t *p, size_t n) {
    char *s[MAX_ARGS + 5], *mem = NULL, *argv[MAX_ARGS + 1];
    char start[32], pidtxt[16];
    int count, i, slot = -1, out, err;
    run_t *r;
    pid_t pid;
    uint8_t reply[4];

    count = parse_strings(p, n, s, MAX_ARGS + 4, &mem);
    if (count < 5) { free(mem); reply_error(id, "bad_exec"); return; }
    if (!valid_run_id(s[0])) { free(mem); reply_error(id, "bad_run_id"); return; }
    if (find_run(s[0])) { free(mem); reply_error(id, "run_exists"); return; }
    for (i = 0; i < MAX_RUNS; i++) if (!runs[i].used) { slot = i; break; }
    if (slot < 0) { free(mem); reply_error(id, "too_many_runs"); return; }

    /* A named working folder must exist: the command never runs somewhere else instead. */
    if (*s[1]) {
        struct stat st;
        if (stat(s[1], &st) < 0 || !S_ISDIR(st.st_mode)) { free(mem); reply_error(id, "workdir_missing"); return; }
    }
    r = &runs[slot];
    memset(r, 0, sizeof *r);
    r->out_fd = r->err_fd = -1;
    snprintf(r->run_id, sizeof r->run_id, "%s", s[0]);
    snprintf(r->dir, sizeof r->dir, "%s/.axon/runs/%s", home, s[0]);
    if (mkdirs(r->dir) < 0) { free(mem); reply_error(id, "mkdir_failed"); return; }
    {
        char po[PATH_MAX], pe[PATH_MAX];
        snprintf(po, sizeof po, "%s/out", r->dir);
        snprintf(pe, sizeof pe, "%s/err", r->dir);
        out = open(po, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
        err = open(pe, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
        r->out_fd = open(po, O_RDONLY | O_CLOEXEC);
        r->err_fd = open(pe, O_RDONLY | O_CLOEXEC);
    }
    if (out < 0 || err < 0 || r->out_fd < 0 || r->err_fd < 0) {
        if (out >= 0) close(out);
        if (err >= 0) close(err);
        close_reads(r);
        free(mem);
        reply_error(id, "open_failed");
        return;
    }
    for (i = 4; i < count; i++) argv[i - 4] = s[i];
    argv[count - 4] = NULL;

    pid = fork();
    if (pid < 0) {
        close(out); close(err); close_reads(r); free(mem);
        reply_error(id, "fork_failed");
        return;
    }
    if (pid == 0) {
        char helper[16];
        int nul, fd;
        sigset_t none;
        setsid();
        signal(SIGPIPE, SIG_DFL);
        signal(SIGTERM, SIG_DFL);
        signal(SIGINT, SIG_DFL);
        signal(SIGHUP, SIG_DFL);
        signal(SIGCHLD, SIG_DFL);
        sigemptyset(&none);
        sigprocmask(SIG_SETMASK, &none, NULL);
        nul = open("/dev/null", O_RDONLY);
        if (nul >= 0) dup2(nul, 0);
        dup2(out, 1);
        dup2(err, 2);
        for (fd = 3; fd < 1024; fd++) close(fd);
        if (chdir(*s[1] ? s[1] : home) < 0) {
            dprintf(2, AXB_NAME ": cannot enter %s: %s\n", *s[1] ? s[1] : home, strerror(errno));
            _exit(126);
        }
        snprintf(helper, sizeof helper, "%d", (int)getppid());
        setenv("AXON_D", r->dir, 1);
        setenv("AXON_RUN", r->run_id, 1);
        setenv("AXON_HELPER", helper, 1);
        /* If this helper is gone when the run ends (replaced, killed), its wrapper fires it. */
        setenv("AXON_ON_DONE", s[2], 1);
        execv(argv[0], argv);
        dprintf(2, AXB_NAME ": cannot run %s: %s\n", argv[0], strerror(errno));
        _exit(127);
    }
    close(out);
    close(err);
    r->used = 1;
    r->attached = 1;
    r->pid = pid;
    r->frame_id = id;
    r->on_done = strdup(s[2]);
    r->ephemeral = strchr(s[3], 'e') != NULL;
    snprintf(pidtxt, sizeof pidtxt, "%d\n", (int)pid);
    write_file(r->dir, "pgid", pidtxt);
    if (start_time_of(pid, start, sizeof start) == 0) {
        strcat(start, "\n");
        write_file(r->dir, "start", start);
    }
    free(mem);
    logmsg("run %s started pid %d", r->run_id, (int)pid);
    put32(reply, (uint32_t)pid);
    if (send_frame(client.fd, F_STARTED, id, reply, 4) < 0) drop_client();
}

static void handle_frame(uint8_t type, uint32_t id, const uint8_t *p, size_t n) {
    char rid[65];
    run_t *r;
    last_activity = time(NULL);
    switch (type) {
    case F_PING:
        if (send_frame(client.fd, F_PONG, id, p, n) < 0) drop_client();
        break;
    case F_EXEC:
        handle_exec(id, p, n);
        break;
    case F_SIGNAL: /* u8 signal | run_id */
        if (n < 2 || n - 1 >= sizeof rid) { reply_error(id, "bad_signal"); break; }
        memcpy(rid, p + 1, n - 1);
        rid[n - 1] = 0;
        r = find_run(rid);
        if (!r) { reply_error(id, "gone"); break; }
        if (p[0] != SIGTERM && p[0] != SIGKILL && p[0] != SIGINT) { reply_error(id, "bad_signal"); break; }
        kill(-r->pid, p[0]);
        break;
    case F_DETACH: /* run_id */
        if (n == 0 || n >= sizeof rid) { reply_error(id, "bad_detach"); break; }
        memcpy(rid, p, n);
        rid[n] = 0;
        r = find_run(rid);
        if (!r) { reply_error(id, "gone"); break; }
        pump(r, 1);
        detach_run(r);
        if (send_frame(client.fd, F_DETACHED, id, rid, n) < 0) drop_client();
        break;
    default:
        reply_error(id, "unknown_frame");
    }
}

/* Read what arrived on [c] and handle every whole frame. Returns -1 when [c] must be closed. */
static int read_conn(conn_t *c) {
    ssize_t r;
    if (!c->buf) c->buf = malloc(MAX_PAYLOAD + 9);
    if (!c->buf) return -1;
    r = recv(c->fd, c->buf + c->len, MAX_PAYLOAD + 9 - c->len, MSG_DONTWAIT);
    if (r == 0) return -1;
    if (r < 0) return (errno == EAGAIN || errno == EINTR) ? 0 : -1;
    c->len += (size_t)r;
    while (c->len >= 9) {
        uint32_t L = get32(c->buf);
        uint8_t type = c->buf[4];
        uint32_t id = get32(c->buf + 5);
        if (L < 5 || L > MAX_PAYLOAD + 5) return -1;
        if (c->len < 4 + (size_t)L) break;
        if (!c->authed) {
            /* The only frame a stranger may send: AUTH, nonce_c(32) | proof(32). */
            uint8_t msg[5 + 64], want[32], back[32];
            if (type != F_AUTH || L != 5 + 64) return -1;
            memcpy(msg, "AXB1C", 5);
            memcpy(msg + 5, c->nonce, 32);
            memcpy(msg + 37, c->buf + 9, 32);
            hmac_sha256(token, 32, msg, sizeof msg, want);
            if (!ct_equal(want, c->buf + 41, 32)) { logmsg("bad proof"); return -1; }
            memcpy(msg, "AXB1S", 5);
            memcpy(msg + 5, c->buf + 9, 32);
            memcpy(msg + 37, c->nonce, 32);
            hmac_sha256(token, 32, msg, sizeof msg, back);
            c->authed = 1;
            if (send_frame(c->fd, F_AUTH_OK, id, back, 32) < 0) return -1;
            /* Nothing is read past AUTH until it is the client (the client waits for AUTH_OK). */
            memmove(c->buf, c->buf + 4 + L, c->len - 4 - L);
            c->len -= 4 + L;
            return 0;
        } else {
            handle_frame(type, id, c->buf + 9, L - 5);
            if (c->fd < 0) return -1;
        }
        memmove(c->buf, c->buf + 4 + L, c->len - 4 - L);
        c->len -= 4 + L;
    }
    return 0;
}

static void greet(conn_t *c) {
    uint8_t hello[1 + 32 + 128];
    int n;
    hello[0] = AXB_PROTO;
    if (random_bytes(c->nonce, 32) < 0) { drop_conn(c); return; }
    memcpy(hello + 1, c->nonce, 32);
    n = snprintf((char *)hello + 33, 128, AXB_NAME " %d %s", AXB_PROTO, exe_sha);
    if (send_frame(c->fd, F_HELLO, 0, hello, 33 + (size_t)n) < 0) drop_conn(c);
}

/* ---------------------------------------------------------------- start-up */

static void self_sha(void) {
    int fd = open("/proc/self/exe", O_RDONLY | O_CLOEXEC);
    uint8_t buf[CHUNK], out[32];
    sha256_t s;
    ssize_t r;
    strcpy(exe_sha, "unknown");
    if (fd < 0) return;
    sha256_init(&s);
    while ((r = read(fd, buf, sizeof buf)) > 0) sha256_update(&s, buf, (size_t)r);
    close(fd);
    sha256_final(&s, out);
    to_hex(out, 32, exe_sha);
}

/* A helper from an earlier Axon process: stop it (its runs live on) before taking its place. */
static void replace_old(const char *pidfile) {
    char buf[32], path[64], cmd[256];
    int fd, i;
    ssize_t r;
    pid_t old;
    fd = open(pidfile, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return;
    r = read(fd, buf, sizeof buf - 1);
    close(fd);
    if (r <= 0) return;
    buf[r] = 0;
    old = (pid_t)atoi(buf);
    if (old <= 1 || old == getpid()) return;
    snprintf(path, sizeof path, "/proc/%d/cmdline", (int)old);
    fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return;
    r = read(fd, cmd, sizeof cmd - 1);
    close(fd);
    if (r <= 0) return;
    cmd[r] = 0;
    if (!strstr(cmd, AXB_NAME)) return;
    kill(old, SIGTERM);
    for (i = 0; i < 30 && kill(old, 0) == 0; i++) usleep(50000);
}

#define AXS(name, msg, digest) { name, msg, digest },
#define AXV(name, key, msg, mac)
#define AXF(name, type, id, payload, frame)
static const struct { const char *name, *msg, *digest; } SHA_VECTORS[] = {
#include "vectors.inc"
};
#undef AXS
#undef AXV
#define AXS(name, msg, digest)
#define AXV(name, key, msg, mac) { name, key, msg, mac },
static const struct { const char *name, *key, *msg, *mac; } HMAC_VECTORS[] = {
#include "vectors.inc"
};
#undef AXV
#undef AXF
#define AXV(name, key, msg, mac)
#define AXF(name, type, id, payload, frame) { name, type, id, payload, frame },
static const struct { const char *name; int type; unsigned id; const char *payload, *frame; } FRAME_VECTORS[] = {
#include "vectors.inc"
};
#undef AXS
#undef AXV
#undef AXF

static int self_test(void) {
    uint8_t a[256], b[256], out[32], h[9];
    char hex[600];
    int fails = 0, n, m;
    size_t i;
    sha256_t s;
    for (i = 0; i < sizeof SHA_VECTORS / sizeof SHA_VECTORS[0]; i++) {
        n = from_hex(SHA_VECTORS[i].msg, a, sizeof a);
        sha256_init(&s); sha256_update(&s, a, (size_t)n); sha256_final(&s, out);
        to_hex(out, 32, hex);
        if (strcmp(hex, SHA_VECTORS[i].digest)) { printf("FAIL %s: %s\n", SHA_VECTORS[i].name, hex); fails++; }
    }
    for (i = 0; i < sizeof HMAC_VECTORS / sizeof HMAC_VECTORS[0]; i++) {
        n = from_hex(HMAC_VECTORS[i].key, a, sizeof a);
        m = from_hex(HMAC_VECTORS[i].msg, b, sizeof b);
        hmac_sha256(a, (size_t)n, b, (size_t)m, out);
        to_hex(out, 32, hex);
        if (strcmp(hex, HMAC_VECTORS[i].mac)) { printf("FAIL %s: %s\n", HMAC_VECTORS[i].name, hex); fails++; }
    }
    for (i = 0; i < sizeof FRAME_VECTORS / sizeof FRAME_VECTORS[0]; i++) {
        n = from_hex(FRAME_VECTORS[i].payload, a, sizeof a);
        frame_header(h, (uint8_t)FRAME_VECTORS[i].type, FRAME_VECTORS[i].id, (size_t)n);
        memcpy(b, h, 9);
        memcpy(b + 9, a, (size_t)n);
        to_hex(b, 9 + (size_t)n, hex);
        if (strcmp(hex, FRAME_VECTORS[i].frame)) { printf("FAIL %s: %s\n", FRAME_VECTORS[i].name, hex); fails++; }
    }
    if (fails) return 1;
    printf("self-test ok\n");
    return 0;
}

int main(int argc, char **argv) {
    char line[256], pidfile[PATH_MAX], path[PATH_MAX], pidtxt[16];
    int lfd, port, nul, one = 1;
    size_t got = 0;
    struct sockaddr_in addr;
    struct sigaction sa;

    if (argc > 1 && strcmp(argv[1], "--self-test") == 0) return self_test();
    if (argc > 1 && strcmp(argv[1], "--version") == 0) { printf(AXB_NAME " %d\n", AXB_PROTO); return 0; }

    snprintf(home, sizeof home, "%s", getenv("HOME") ? getenv("HOME") : "/data/data/com.termux/files/home");

    /* "PORT TOKENHEX\n" on stdin; nothing secret is ever in argv or on disk. */
    while (got < sizeof line - 1) {
        ssize_t r = read(0, line + got, 1);
        if (r <= 0 || line[got] == '\n') break;
        got++;
    }
    line[got] = 0;
    {
        char hexs[80];
        if (sscanf(line, "%d %79s", &port, hexs) != 2 || port < 1024 || port > 65535 ||
            strlen(hexs) != 64 || from_hex(hexs, token, 32) != 32) {
            fprintf(stderr, AXB_NAME ": expected 'PORT TOKENHEX' on stdin\n");
            return 2;
        }
        memset(hexs, 0, sizeof hexs);
        memset(line, 0, sizeof line);
    }

    snprintf(path, sizeof path, "%s/.axon", home);
    mkdirs(path);
    snprintf(path, sizeof path, "%s/.axon/bridge.log", home);
    logf_ = fopen(path, "we");
    snprintf(pidfile, sizeof pidfile, "%s/.axon/bridge.pid", home);
    replace_old(pidfile);
    self_sha();

    memset(&sa, 0, sizeof sa);
    sa.sa_handler = on_stop;
    sigaction(SIGTERM, &sa, NULL);
    sigaction(SIGINT, &sa, NULL);
    sigaction(SIGHUP, &sa, NULL);
    sa.sa_handler = on_child;
    sigaction(SIGCHLD, &sa, NULL);
    signal(SIGPIPE, SIG_IGN);

    lfd = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (lfd < 0) return 3;
    setsockopt(lfd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof one);
    memset(&addr, 0, sizeof addr);
    addr.sin_family = AF_INET;
    addr.sin_port = htons((uint16_t)port);
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    if (bind(lfd, (struct sockaddr *)&addr, sizeof addr) < 0 || listen(lfd, 4) < 0) {
        logmsg("cannot listen on %d: %s", port, strerror(errno));
        return 3;
    }
    snprintf(pidtxt, sizeof pidtxt, "%d\n", (int)getpid());
    {
        int fd = open(pidfile, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
        if (fd >= 0) { if (write(fd, pidtxt, strlen(pidtxt)) < 0) logmsg("pidfile: %s", strerror(errno)); close(fd); }
    }
    /* Termux keeps whatever a task prints until it ends: print nothing from here on. */
    nul = open("/dev/null", O_RDWR);
    if (nul >= 0) { dup2(nul, 0); dup2(nul, 1); dup2(nul, 2); if (nul > 2) close(nul); }
    logmsg("listening on 127.0.0.1:%d, %s", port, exe_sha);
    last_activity = time(NULL);

    while (!stop_flag) {
        struct pollfd fds[3];
        int nf = 0, ci = -1, pi = -1, timeout, i;
        time_t now;
        fds[nf].fd = lfd; fds[nf].events = POLLIN; nf++;
        if (client.fd >= 0) { ci = nf; fds[nf].fd = client.fd; fds[nf].events = POLLIN; nf++; }
        if (pending.fd >= 0) { pi = nf; fds[nf].fd = pending.fd; fds[nf].events = POLLIN; nf++; }
        timeout = attached_runs() ? 30 : 1000;
        if (poll(fds, (nfds_t)nf, timeout) < 0 && errno != EINTR) break;
        reap();
        for (i = 0; i < MAX_RUNS; i++) if (runs[i].used && runs[i].attached) pump(&runs[i], 0);
        now = time(NULL);

        if (fds[0].revents & POLLIN) {
            int fd = accept4(lfd, NULL, NULL, SOCK_CLOEXEC);
            if (fd >= 0) {
                if (pending.fd >= 0) {
                    close(fd); /* one stranger at a time */
                } else {
                    struct timeval tv = { 5, 0 };
                    setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof tv);
                    pending.fd = fd;
                    pending.authed = 0;
                    pending.len = 0;
                    pending.deadline = now + AUTH_DEADLINE_S;
                    greet(&pending);
                }
            }
        }
        if (pi >= 0 && pending.fd >= 0 && (fds[pi].revents & (POLLIN | POLLHUP | POLLERR))) {
            if (read_conn(&pending) < 0) {
                drop_conn(&pending);
            } else if (pending.authed) {
                /* The new client replaces the old one; the old one's runs carry on detached. */
                uint8_t *keep = client.buf;
                drop_client();
                client = pending;
                if (!client.buf) client.buf = keep; else free(keep);
                pending.fd = -1;
                pending.authed = 0;
                pending.len = 0;
                pending.buf = NULL;
                last_activity = now;
                logmsg("client attached");
            }
        }
        if (pending.fd >= 0 && now > pending.deadline) drop_conn(&pending);
        if (ci >= 0 && client.fd >= 0 && (fds[ci].revents & (POLLIN | POLLHUP | POLLERR))) {
            if (read_conn(&client) < 0) drop_client();
        }
        if (live_runs()) last_activity = now;
        if (now - last_activity > IDLE_EXIT_S) { logmsg("idle, exiting"); break; }
    }

    /*
     * Leaving (replaced, idle, stopped): every run carries on. Nobody here reaps it any more, so
     * its own wrapper (Axon's RUN_WRAP) fires its on-done at the end, seeing this helper gone.
     */
    {
        int i;
        for (i = 0; i < MAX_RUNS; i++) if (runs[i].used) detach_run(&runs[i]);
    }
    drop_client();
    drop_conn(&pending);
    close(lfd);
    {
        char buf[32];
        int fd = open(pidfile, O_RDONLY | O_CLOEXEC);
        ssize_t r = fd >= 0 ? read(fd, buf, sizeof buf - 1) : -1;
        if (fd >= 0) close(fd);
        if (r > 0) { buf[r] = 0; if (atoi(buf) == (int)getpid()) unlink(pidfile); }
    }
    logmsg("bye");
    return 0;
}
