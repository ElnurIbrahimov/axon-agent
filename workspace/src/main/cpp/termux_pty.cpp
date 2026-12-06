#include <jni.h>
#include <android/log.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/resource.h>
#include <sys/syscall.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <termios.h>
#include <unistd.h>
#include <vector>

#define LOG_TAG "RikkaTermuxJni"

static char *copy_java_string(JNIEnv *env, jstring value) {
    if (value == nullptr) return nullptr;
    const char *chars = env->GetStringUTFChars(value, nullptr);
    if (chars == nullptr) return nullptr;
    char *copy = strdup(chars);
    env->ReleaseStringUTFChars(value, chars);
    return copy;
}

static std::vector<char *> copy_java_string_array(JNIEnv *env, jobjectArray values) {
    std::vector<char *> result;
    if (values == nullptr) return result;
    const jsize length = env->GetArrayLength(values);
    result.reserve(static_cast<size_t>(length));
    for (jsize i = 0; i < length; i++) {
        auto value = static_cast<jstring>(env->GetObjectArrayElement(values, i));
        result.push_back(copy_java_string(env, value));
        env->DeleteLocalRef(value);
    }
    return result;
}

static void free_string_vector(std::vector<char *> &values) {
    for (char *value: values) {
        free(value);
    }
    values.clear();
}

// The two helpers below run in the forked child, between fork() and execve(). The parent is a
// multithreaded runtime, so another thread may have held a lock (malloc's included) at the
// moment of fork: only async-signal-safe calls are allowed there, which is why /proc/self/fd is
// read with the raw getdents64 syscall into a stack buffer rather than with opendir().

// A blocked signal mask survives both fork() and execve(), and the runtime keeps SIGPIPE, SIGQUIT
// and SIGUSR1 blocked in its threads; an ignored signal survives execve() too (only handlers are
// reset), so anything the app process ignores would stay ignored in the shell. Give the new
// program the default state instead, as Termux's own subprocess code does for the mask.
static void reset_signals_in_child() {
    struct sigaction default_action = {};
    default_action.sa_handler = SIG_DFL;
    sigemptyset(&default_action.sa_mask);
    // 1..31 are Linux's standard signals; the real-time ones above include signals bionic
    // reserves for itself, so they are left alone.
    for (int sig = 1; sig < 32; sig++) {
        if (sig != SIGKILL && sig != SIGSTOP) sigaction(sig, &default_action, nullptr);
    }
    sigset_t none;
    sigemptyset(&none);
    sigprocmask(SIG_SETMASK, &none, nullptr);
}

// Closes every descriptor above stderr, so the new program inherits only the terminal: the
// runtime and its libraries may hold descriptors without O_CLOEXEC. If /proc is unreadable, every
// number below the descriptor limit (capped) is closed instead.
static void close_inherited_fds() {
    const int dir = open("/proc/self/fd", O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (dir < 0) {
        int max_fd = 65536;
        rlimit limit = {};
        if (getrlimit(RLIMIT_NOFILE, &limit) == 0 && limit.rlim_cur < static_cast<rlim_t>(max_fd)) {
            max_fd = static_cast<int>(limit.rlim_cur);
        }
        for (int fd = STDERR_FILENO + 1; fd < max_fd; fd++) close(fd);
        return;
    }
    alignas(dirent64) char buffer[4096];
    long length;
    while ((length = syscall(SYS_getdents64, dir, buffer, sizeof(buffer))) > 0) {
        for (long offset = 0; offset < length;) {
            const auto *entry = reinterpret_cast<const dirent64 *>(buffer + offset);
            offset += entry->d_reclen;
            int fd = 0;
            bool numeric = entry->d_name[0] != '\0';
            for (const char *c = entry->d_name; *c != '\0' && numeric; c++) {
                numeric = *c >= '0' && *c <= '9';
                fd = fd * 10 + (*c - '0');
            }
            if (numeric && fd > STDERR_FILENO && fd != dir) close(fd);
        }
    }
    close(dir);
}

static int open_pty_master(char *slave_name, size_t slave_name_size) {
    const int master = posix_openpt(O_RDWR | O_CLOEXEC);
    if (master < 0) return -1;
    if (grantpt(master) != 0 || unlockpt(master) != 0 || ptsname_r(master, slave_name, slave_name_size) != 0) {
        close(master);
        return -1;
    }
    return master;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_termux_terminal_JNI_createSubprocess(
        JNIEnv *env,
        jclass,
        jstring cmd,
        jstring cwd,
        jobjectArray args,
        jobjectArray envVars,
        jintArray processId,
        jint rows,
        jint columns) {
    char slave_name[128] = {};
    const int master = open_pty_master(slave_name, sizeof(slave_name));
    if (master < 0) {
        __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, "open pty failed: %s", strerror(errno));
        return -1;
    }

    char *command = copy_java_string(env, cmd);
    char *working_dir = copy_java_string(env, cwd);
    std::vector<char *> java_args = copy_java_string_array(env, args);
    std::vector<char *> java_env = copy_java_string_array(env, envVars);

    std::vector<char *> argv;
    argv.reserve(java_args.size() + 2);
    argv.push_back(command);
    for (char *arg: java_args) {
        argv.push_back(arg);
    }
    argv.push_back(nullptr);

    java_env.push_back(nullptr);

    const pid_t pid = fork();
    if (pid < 0) {
        __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, "fork failed: %s", strerror(errno));
        close(master);
        free(command);
        free(working_dir);
        free_string_vector(java_args);
        free_string_vector(java_env);
        return -1;
    }

    if (pid == 0) {
        reset_signals_in_child();
        setsid();
        const int slave = open(slave_name, O_RDWR);
        if (slave < 0) _exit(127);
        ioctl(slave, TIOCSCTTY, 0);

        winsize size = {};
        size.ws_row = static_cast<unsigned short>(rows);
        size.ws_col = static_cast<unsigned short>(columns);
        ioctl(slave, TIOCSWINSZ, &size);

        dup2(slave, STDIN_FILENO);
        dup2(slave, STDOUT_FILENO);
        dup2(slave, STDERR_FILENO);
        if (slave > STDERR_FILENO) close(slave);
        close(master);
        close_inherited_fds();

        if (working_dir != nullptr && working_dir[0] != '\0') {
            chdir(working_dir);
        }

        execve(command, argv.data(), java_env.data());
        _exit(127);
    }

    if (processId != nullptr) {
        jint process_ids[1] = {static_cast<jint>(pid)};
        env->SetIntArrayRegion(processId, 0, 1, process_ids);
    }

    free(command);
    free(working_dir);
    free_string_vector(java_args);
    free_string_vector(java_env);
    return master;
}

extern "C" JNIEXPORT void JNICALL
Java_com_termux_terminal_JNI_setPtyWindowSize(JNIEnv *, jclass, jint fd, jint rows, jint columns) {
    winsize size = {};
    size.ws_row = static_cast<unsigned short>(rows);
    size.ws_col = static_cast<unsigned short>(columns);
    ioctl(fd, TIOCSWINSZ, &size);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_termux_terminal_JNI_waitFor(JNIEnv *, jclass, jint pid) {
    int status = 0;
    if (waitpid(pid, &status, 0) < 0) return -1;
    if (WIFEXITED(status)) return WEXITSTATUS(status);
    if (WIFSIGNALED(status)) return 128 + WTERMSIG(status);
    return status;
}

extern "C" JNIEXPORT void JNICALL
Java_com_termux_terminal_JNI_close(JNIEnv *, jclass, jint fd) {
    close(fd);
}
