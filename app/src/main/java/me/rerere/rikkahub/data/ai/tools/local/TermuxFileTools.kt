package me.rerere.rikkahub.data.ai.tools.local

import android.content.Context
import java.util.Base64
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.ToolEffect
import me.rerere.rikkahub.data.ai.tools.withEffect

/**
 * File tools for Termux's home. The model used to read files with `cat` through
 * termux_run_command (cut at the stdout cap) and write them by embedding the content in a
 * shell command line, where quotes, `$` and backslashes broke it. Here the content never
 * becomes shell text: it travels base64-encoded as positional arguments to a fixed script,
 * in chunks below the kernel's per-argument limit (MAX_ARG_STRLEN, 128 KiB).
 */
internal object TermuxFiles {
    /** Bytes of file text one read call returns. */
    const val READ_MAX_BYTES = 48_000

    /** Largest file content one write call accepts; it travels in [ARG_CHUNK_CHARS] pieces. */
    const val WRITE_MAX_BYTES = 1_000_000

    /** Largest file termux_edit_file loads to edit in place. */
    const val EDIT_MAX_BYTES = 512_000

    const val DEFAULT_MAX_LINES = 400

    /**
     * Raw bytes per read call: 48K characters of base64, which Termux returns whole even when
     * stderr has text too (it keeps 50K per stream then, 100K for one). A whole-file read in one
     * result used to come back cut from the front past about 75 KB, and decode into garbage.
     */
    const val READ_CHUNK_BYTES = 36_000

    /** Over the fast bridge there is no 100K cap: 768 KiB a piece, 1 MiB of base64. */
    const val READ_CHUNK_BYTES_BRIDGE = 786_432

    /** Base64 pieces per write call over the bridge (each argument stays under Linux's 128K limit). */
    const val WRITE_PIECES_PER_CALL_BRIDGE = 8

    /**
     * base64 characters per positional argument and per write call: below MAX_ARG_STRLEN, and small
     * enough that one RUN_COMMAND intent stays far under Android's ~500 KB Binder limit.
     */
    private const val ARG_CHUNK_CHARS = 96_000

    /** `~/x` and relative paths land in Termux home; absolute paths are kept. */
    fun resolve(path: String): String {
        val p = path.trim()
        return when {
            p == "~" -> TERMUX_HOME
            p.startsWith("~/") -> TERMUX_HOME + p.removePrefix("~")
            p.startsWith("/") -> p
            else -> "$TERMUX_HOME/$p"
        }
    }

    /**
     * Secrets this tool never reads or writes, whatever the approval: keys, credential
     * stores and env files. The shell tools stay the explicit, approved way to touch them.
     */
    fun isCredentialPath(path: String): Boolean {
        val segments = path.lowercase().split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty()) return false
        if (segments.any { it in CREDENTIAL_DIRS }) return true
        val leaf = segments.last()
        if (leaf in CREDENTIAL_FILES) return true
        if (leaf == ".env" || leaf.startsWith(".env.")) return true
        if (CREDENTIAL_SUFFIXES.any { leaf.endsWith(it) }) return true
        val joined = "/" + segments.joinToString("/")
        if (CREDENTIAL_PATH_ENDINGS.any { joined.endsWith(it) }) return true
        return leaf.startsWith("id_rsa") || leaf.startsWith("id_ed25519") || leaf.startsWith("id_ecdsa")
    }

    /** Tokens kept under a generic file name, recognisable only with their folder. */
    private val CREDENTIAL_PATH_ENDINGS = listOf(
        "/.cache/huggingface/token",
        "/.huggingface/token",
        "/.codex/auth.json",
    )

    /**
     * Inside Termux's home, which the agent works in, and not under `~/storage`, whose links lead
     * into the phone's shared storage. Reading anywhere else asks first.
     */
    fun insideHome(path: String): Boolean {
        val normalised = normalise(resolve(path))
        // /data/data is a link to /data/user/0, so a resolved path may name home either way.
        return HOME_ALIASES.any { home ->
            (normalised == home || normalised.startsWith("$home/")) &&
                normalised != "$home/storage" && !normalised.startsWith("$home/storage/")
        }
    }

    // Termux's home, as another app's fixed path: nothing here is Axon's own storage.
    @android.annotation.SuppressLint("SdCardPath")
    private val HOME_ALIASES = listOf(TERMUX_HOME.trimEnd('/'), "/data/user/0/com.termux/files/home")

    /** `.` and `..` resolved by name, so `~/../../x` is not taken for a path inside home. */
    internal fun normalise(path: String): String {
        val out = ArrayDeque<String>()
        for (segment in path.split('/')) {
            when (segment) {
                "", "." -> Unit
                ".." -> out.removeLastOrNull()
                else -> out.addLast(segment)
            }
        }
        return "/" + out.joinToString("/")
    }

    /** Shell start-up files, where tokens are often exported. */
    private val RC_FILES = setOf(".bashrc", ".zshrc", ".profile", ".bash_profile", ".zprofile", ".envrc", "bash.bashrc")
    private val EXPORT_LINE = Regex("""^(\s*(?:export\s+)?)([A-Za-z_][A-Za-z0-9_]*)=(.*)$""")

    const val MASK = "[secret masked]"

    /** In a start-up file, the value of a secret-named variable is masked: `export OPENAI_API_KEY=[secret masked]`. */
    fun maskRcSecrets(path: String, text: String): String {
        val leaf = path.substringAfterLast('/')
        if (leaf !in RC_FILES) return text
        return text.lines().joinToString("\n") { line ->
            val m = EXPORT_LINE.matchEntire(line) ?: return@joinToString line
            val (prefix, name, value) = m.destructured
            if (value.isNotBlank() && me.rerere.rikkahub.utils.SecretRedaction.isSensitiveKey(name)) "$prefix$name=$MASK" else line
        }
    }

    /**
     * Mask by the requested name or the real one: a dotfiles setup links `~/.bashrc` to
     * `dotfiles/bashrc`, whose own name is no start-up file.
     */
    fun maskRcSecretsFor(requested: String, real: String?, text: String): String {
        val realLeaf = real?.substringAfterLast('/')?.removePrefix(".")
        val looksRc = isRcFile(requested) || (realLeaf != null && isRcFile("." + realLeaf)) || (real != null && isRcFile(real))
        return if (looksRc) maskRcSecrets("/.bashrc", text) else text
    }

    private fun isRcFile(path: String) = path.substringAfterLast('/') in RC_FILES

    /** Writing a masked value back would replace the real secret with the mask. */
    fun carriesMask(text: String): Boolean = text.contains(MASK)

    private val CREDENTIAL_DIRS = setOf(".ssh", ".gnupg", ".password-store", ".aws", ".kube", ".docker", "gcloud")
    private val CREDENTIAL_FILES = setOf(
        ".netrc", ".git-credentials", ".npmrc", ".pypirc", "hosts.yml", "credentials", "credentials.json",
        // Claude Code's login.
        ".credentials.json",
        // Shell histories carry pasted tokens and passwords; these hold service credentials.
        ".bash_history", ".zsh_history", ".python_history", ".node_repl_history", ".mysql_history",
        ".psql_history", "rclone.conf", "credentials.toml", ".vault-token", ".pgpass", ".my.cnf",
        ".s3cfg", ".boto",
    )
    private val CREDENTIAL_SUFFIXES = listOf(".pem", ".key", ".p12", ".pfx", ".keystore", ".jks")

    fun encodeChunks(bytes: ByteArray): List<String> =
        Base64.getEncoder().encodeToString(bytes).chunked(ARG_CHUNK_CHARS).ifEmpty { listOf("") }

    /**
     * `$1` path, `$2` from_line, `$3` max_lines, `$4` byte cap. Prints a header then base64 of up to
     * cap+1 bytes, so the caller can tell a page that was cut mid-line ([pageOf]). awk counts a last
     * line without a newline, which `wc -l` missed. stderr is silenced: any text there shrinks
     * what Termux returns of stdout.
     */
    const val READ_SCRIPT =
        "exec 2>/dev/null; f=\"\$1\"; [ -e \"\$f\" ] || { echo rk_err=not_found; exit 3; }; " +
            // Wave 1, B4: resolved once, then read only through the real path the caller judges.
            "r=\$(realpath -m -- \"\$f\") || r=; echo \"rk_real=\$r\"; [ -n \"\$r\" ] || { echo rk_err=unresolved; exit 3; }; " +
            "[ -d \"\$r\" ] && { echo rk_err=is_directory; exit 3; }; " +
            "[ -r \"\$r\" ] || { echo rk_err=not_readable; exit 3; }; " +
            "echo \"rk_total=\$(awk 'END{print NR}' \"\$r\")\"; echo \"rk_size=\$(wc -c < \"\$r\")\"; " +
            "sed -n \"\$2,\$((\$2 + \$3 - 1))p\" \"\$r\" | head -c \"\$((\$4 + 1))\" | base64 | tr -d '\\n'"

    /** `$1` path. Where it really leads, its size and its checksum: the frame for a chunked read. */
    const val STAT_SCRIPT =
        "exec 2>/dev/null; f=\"\$1\"; [ -f \"\$f\" ] || { echo rk_err=not_found; exit 3; }; " +
            "r=\$(realpath -m -- \"\$f\") || r=; echo \"rk_real=\$r\"; [ -n \"\$r\" ] || { echo rk_err=unresolved; exit 3; }; " +
            "echo \"rk_size=\$(wc -c < \"\$r\")\"; echo \"rk_sha=\$(sha256sum < \"\$r\" | cut -d' ' -f1)\""

    /** `$1` file, `$2` byte offset, `$3` byte count. One slice, base64 on one line. */
    const val CHUNK_SCRIPT =
        "exec 2>/dev/null; tail -c +\"\$((\$2 + 1))\" -- \"\$1\" | head -c \"\$3\" | base64 | tr -d '\\n'"

    /**
     * `$1` target. Where the path really leads, with nothing made yet (wave 3, B4 minor): the
     * caller refuses before any folder or temp file exists.
     */
    const val WRITE_PLAN_SCRIPT =
        "exec 2>/dev/null; f=\"\$1\"; r=\$(realpath -m -- \"\$f\") || r=; [ -n \"\$r\" ] || { echo rk_err=unresolved; exit 3; }; " +
            "[ -d \"\$r\" ] && { echo rk_err=is_directory; exit 3; }; echo \"rk_real=\$r\""

    /**
     * `$1` target. Makes its folder, resolves where the path really leads (a link is written
     * through, not replaced by a plain file), and starts an empty temp file beside the real target.
     */
    const val WRITE_BEGIN_SCRIPT =
        "exec 2>/dev/null; f=\"\$1\"; mkdir -p \"\$(dirname \"\$f\")\" || { echo rk_err=mkdir_failed; exit 4; }; " +
            "r=\$(realpath -m -- \"\$f\" || echo \"\$f\"); [ -d \"\$r\" ] && { echo rk_err=is_directory; exit 3; }; t=\"\$r.rk_tmp\"; " +
            ": > \"\$t\" || { echo rk_err=not_writable; exit 5; }; echo \"rk_real=\$r\"; echo \"rk_tmp=\$t\""

    /** `$1` temp file, `$2...` base64 pieces appended to it. */
    const val WRITE_PART_SCRIPT =
        "exec 2>/dev/null; t=\"\$1\"; shift; for c in \"\$@\"; do printf %s \"\$c\"; done | base64 -d >> \"\$t\" || exit 5"

    /**
     * `$1` temp, `$2` real target, `$3` sha256, `$4` write|append. Checks the bytes arrived whole,
     * keeps the target's mode (an edited script stays executable), then moves it into place.
     */
    const val WRITE_COMMIT_SCRIPT =
        "exec 2>/dev/null; t=\"\$1\"; f=\"\$2\"; got=\$(sha256sum < \"\$t\" | cut -d' ' -f1); " +
            "[ \"\$got\" = \"\$3\" ] || { rm -f \"\$t\"; echo rk_err=checksum_mismatch; exit 6; }; " +
            "if [ \"\$4\" = append ]; then cat \"\$t\" >> \"\$f\" && rm -f \"\$t\" || { rm -f \"\$t\"; exit 5; }; " +
            "else [ -e \"\$f\" ] && chmod --reference=\"\$f\" \"\$t\"; mv -f \"\$t\" \"\$f\" || { rm -f \"\$t\"; exit 5; }; fi; " +
            "echo \"rk_size=\$(wc -c < \"\$f\")\""

    /** `$1` temp file to drop after a refused or failed write. */
    const val WRITE_ABORT_SCRIPT = "exec 2>/dev/null; rm -f -- \"\$1\""

    data class ReadPage(
        val totalLines: Int,
        val sizeBytes: Long,
        val text: String,
        /** The page stopped at the byte cap inside one very long line. */
        val lineTruncated: Boolean = false,
    )

    /**
     * Cut a raw page (up to cap+1 bytes) at its last whole line. The old cut stopped mid-line and the
     * next page skipped the rest of that line, so a minified file looked fully read.
     */
    fun pageOf(raw: ByteArray, capBytes: Int): Pair<ByteArray, Boolean> {
        if (raw.size <= capBytes) return raw to false
        val lastNewline = (capBytes - 1 downTo 0).firstOrNull { raw[it] == '\n'.code.toByte() }
        if (lastNewline != null) return raw.copyOfRange(0, lastNewline + 1) to false
        // One line longer than the cap: return what fits, on a character boundary, and say so.
        var end = capBytes
        while (end > 0 && (raw[end].toInt() and 0xC0) == 0x80) end--
        return raw.copyOfRange(0, end) to true
    }

    /**
     * True when the script reports that the path really resolves into a credential store. The
     * name the model gave is checked before the read; this catches a harmless-looking symlink.
     */
    fun readsCredential(stdout: String): Boolean =
        stdout.lineSequence().firstOrNull { it.startsWith("rk_real=") }
            ?.removePrefix("rk_real=")?.trim()
            ?.let(::isCredentialPath) == true

    /**
     * Wave 1, B4: the refusal for a read whose real path ([stdout]'s rk_real) is in his shared
     * storage, or unknown, when the path asked for ([requested]) was not one ShellRisk counts as
     * his storage (that one asked him first). Null when the read may be returned, or nothing was
     * read (an error before rk_real). A link anywhere (`$PREFIX/tmp/s` into /storage) is caught.
     */
    fun storageRefusal(requested: String, stdout: String): String? {
        val head = headerOf(stdout)
        if (!head.containsKey("rk_real") && head.containsKey("rk_err")) return null
        return realPathRefusal(requested, head["rk_real"])
    }

    /** [storageRefusal] for a real path already known (a stat, a write's target). */
    fun realPathRefusal(requested: String, real: String?): String? {
        val requestedStorage = me.rerere.rikkahub.data.ai.tools.ShellRisk.readsPersonalData(
            "termux_read_file",
            buildJsonObject { put("path", requested) }.toString(),
        )
        if (requestedStorage) return null
        return if (me.rerere.rikkahub.data.ai.tools.ShellRisk.resolvesIntoSharedStorage(real)) "resolves_into_shared_storage" else null
    }

    /**
     * Wave 3, N1: the back-stop for a write: its real path ([real], realpath's answer) is a start-up
     * file or a client config, or unknown, while the path asked for ([requested]) was not judged one
     * (that one asked with a hold already). A link elsewhere into `~/.bash_login` is caught here.
     */
    fun startupRefusal(requested: String, real: String?): String? {
        if (me.rerere.rikkahub.data.ai.tools.ShellRisk.termuxPathIsStartup(requested)) return null
        return if (me.rerere.rikkahub.data.ai.tools.ShellRisk.resolvesIntoStartupFile(real)) "resolves_into_startup_file" else null
    }

    /** Parse READ_SCRIPT output: header lines, then the base64 page. Null text = binary. */
    fun parseRead(stdout: String, capBytes: Int = READ_MAX_BYTES): Result<ReadPage> {
        val lines = stdout.trimEnd().split('\n')
        lines.firstOrNull { it.startsWith("rk_err=") }?.let {
            return Result.failure(IllegalStateException(it.removePrefix("rk_err=")))
        }
        val total = lines.firstOrNull { it.startsWith("rk_total=") }?.removePrefix("rk_total=")?.trim()?.toIntOrNull()
            ?: return Result.failure(IllegalStateException("unexpected_output"))
        val size = lines.firstOrNull { it.startsWith("rk_size=") }?.removePrefix("rk_size=")?.trim()?.toLongOrNull() ?: 0L
        val body = lines.filterNot { it.startsWith("rk_") }.joinToString("").trim()
        val raw = runCatching { Base64.getDecoder().decode(body) }.getOrElse {
            return Result.failure(IllegalStateException("unexpected_output"))
        }
        if (raw.any { it == 0.toByte() }) return Result.failure(IllegalStateException("binary_file"))
        val (bytes, cutMidLine) = pageOf(raw, capBytes)
        return Result.success(
            ReadPage(totalLines = total, sizeBytes = size, text = bytes.toString(Charsets.UTF_8), lineTruncated = cutMidLine),
        )
    }

    /** Header lines (`rk_key=value`) of a STAT/WRITE_BEGIN/WRITE_COMMIT run. */
    fun headerOf(stdout: String): Map<String, String> =
        stdout.lineSequence().filter { it.startsWith("rk_") && it.contains('=') }
            .associate { it.substringBefore('=') to it.substringAfter('=').trim() }

    fun sha256Hex(bytes: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    sealed interface EditOutcome {
        data class Edited(val text: String, val replacements: Int) : EditOutcome
        data class Refused(val reason: String) : EditOutcome
    }

    /** Exact-text replacement: one match unless [replaceAll]; no match or ambiguity refuses. */
    fun applyEdit(original: String, oldText: String, newText: String, replaceAll: Boolean): EditOutcome {
        if (oldText.isEmpty()) return EditOutcome.Refused("old_text_empty")
        // Non-overlapping occurrences - the ones a replacement actually touches.
        var count = 0
        var i = original.indexOf(oldText)
        while (i >= 0) {
            count++
            i = original.indexOf(oldText, i + oldText.length)
        }
        return when {
            count == 0 -> EditOutcome.Refused("old_text_not_found")
            count > 1 && !replaceAll -> EditOutcome.Refused("old_text_matches_$count")
            else -> EditOutcome.Edited(
                text = if (replaceAll) original.replace(oldText, newText) else original.replaceFirst(oldText, newText),
                replacements = if (replaceAll) count else 1,
            )
        }
    }
}

/** Runs one of the [TermuxFiles] scripts in Termux: `bash -c script rikkahub args...`. A test seam. */
internal typealias TermuxScriptRunner = suspend (script: String, args: List<String>) -> CaptureResult

internal sealed interface FileTransfer {
    class Read(val bytes: ByteArray, val realPath: String) : FileTransfer
    data class Written(val realPath: String, val sizeBytes: Long) : FileTransfer
    data class Failed(val error: String, val detail: String? = null, val capture: CaptureResult? = null) : FileTransfer
}

private val BASE64_TEXT = Regex("[A-Za-z0-9+/]*={0,2}")

/**
 * A whole file, in pieces Termux returns whole, checked against the checksum taken first. One
 * whole-file result used to come back cut from the front past about 75 KB; a skill import could
 * then decode that cut into garbage and install it as VERIFIED.
 */
internal suspend fun readTermuxBytes(run: TermuxScriptRunner, path: String, maxBytes: Long): FileTransfer {
    val stat = run(TermuxFiles.STAT_SCRIPT, listOf(path))
    if (stat !is CaptureResult.Success) return FileTransfer.Failed("termux_failed", capture = stat)
    val head = TermuxFiles.headerOf(stat.stdout)
    head["rk_err"]?.let { return FileTransfer.Failed(it) }
    val size = head["rk_size"]?.toLongOrNull() ?: return FileTransfer.Failed("unexpected_output")
    if (size > maxBytes) return FileTransfer.Failed("too_large", "$size bytes; the limit is $maxBytes")
    val out = java.io.ByteArrayOutputStream(size.toInt())
    var offset = 0L
    while (offset < size) {
        val chunk = if (TermuxBridge.isConnected) TermuxFiles.READ_CHUNK_BYTES_BRIDGE else TermuxFiles.READ_CHUNK_BYTES
        val want = minOf(chunk.toLong(), size - offset).toInt()
        // Wave 1, B4: the slices come from the real path the stat resolved, not the name given.
        val res = run(TermuxFiles.CHUNK_SCRIPT, listOf(head["rk_real"]?.takeIf { it.isNotBlank() } ?: path, offset.toString(), want.toString()))
        if (res !is CaptureResult.Success) return FileTransfer.Failed("termux_failed", capture = res)
        val text = res.stdout.trim()
        if (res.stdoutDropped > 0 || text.length % 4 != 0 || !BASE64_TEXT.matches(text)) {
            return FileTransfer.Failed("transfer_damaged", "a piece of the file did not arrive whole")
        }
        val bytes = Base64.getDecoder().decode(text)
        if (bytes.size != want) return FileTransfer.Failed("file_changed", "the file changed while it was read")
        out.write(bytes)
        offset += want
    }
    val data = out.toByteArray()
    val sha = head["rk_sha"].orEmpty()
    if (sha.isNotEmpty() && TermuxFiles.sha256Hex(data) != sha) {
        return FileTransfer.Failed("checksum_mismatch", "the file changed while it was read, or arrived damaged")
    }
    return FileTransfer.Read(data, head["rk_real"] ?: path)
}

/**
 * Write [bytes] to [path] in pieces small enough for one RUN_COMMAND each, then check and move
 * them into place. The target's real path is used, so a symlinked dotfile is written through, and
 * its mode is kept, so an edited script stays executable. [refuse] sees the real path first.
 */
internal suspend fun writeTermuxBytes(
    run: TermuxScriptRunner,
    path: String,
    bytes: ByteArray,
    append: Boolean,
    refuse: (realPath: String) -> Boolean = { false },
    /** Wave 1, B4: another refusal of the real path, by its error code (resolves_into_shared_storage). */
    refuseWith: (realPath: String) -> String? = { null },
): FileTransfer {
    // Wave 3, B4 minor: decide on the real path before anything is made, so a refused write
    // leaves no folder or temp file in his storage.
    val plan = run(TermuxFiles.WRITE_PLAN_SCRIPT, listOf(path))
    if (plan !is CaptureResult.Success) return FileTransfer.Failed("termux_failed", capture = plan)
    val planned = TermuxFiles.headerOf(plan.stdout)
    planned["rk_err"]?.let { return FileTransfer.Failed(it) }
    val target = planned["rk_real"]?.takeIf { it.isNotBlank() } ?: return FileTransfer.Failed("unexpected_output")
    if (refuse(target)) return FileTransfer.Failed("credential_path_refused", target)
    refuseWith(target)?.let { code -> return FileTransfer.Failed(code, target) }
    val begin = run(TermuxFiles.WRITE_BEGIN_SCRIPT, listOf(path))
    if (begin !is CaptureResult.Success) return FileTransfer.Failed("termux_failed", capture = begin)
    val head = TermuxFiles.headerOf(begin.stdout)
    head["rk_err"]?.let { return FileTransfer.Failed(it) }
    val real = head["rk_real"] ?: return FileTransfer.Failed("unexpected_output")
    val tmp = head["rk_tmp"] ?: return FileTransfer.Failed("unexpected_output")
    // A link swapped in between the plan and the start: stop and leave nothing.
    if (real != target || refuse(real) || refuseWith(real) != null) {
        run(TermuxFiles.WRITE_ABORT_SCRIPT, listOf(tmp))
        return FileTransfer.Failed(if (real != target) "file_changed" else refuseWith(real) ?: "credential_path_refused", real)
    }
    val perCall = if (TermuxBridge.isConnected) TermuxFiles.WRITE_PIECES_PER_CALL_BRIDGE else 1
    for (pieces in TermuxFiles.encodeChunks(bytes).chunked(perCall)) {
        val part = run(TermuxFiles.WRITE_PART_SCRIPT, listOf(tmp) + pieces)
        if (part !is CaptureResult.Success || part.exitCode != 0) {
            run(TermuxFiles.WRITE_ABORT_SCRIPT, listOf(tmp))
            return FileTransfer.Failed("write_failed", capture = part.takeIf { it !is CaptureResult.Success })
        }
    }
    val commit = run(
        TermuxFiles.WRITE_COMMIT_SCRIPT,
        listOf(tmp, real, TermuxFiles.sha256Hex(bytes), if (append) "append" else "write"),
    )
    if (commit !is CaptureResult.Success) return FileTransfer.Failed("termux_failed", capture = commit)
    val done = TermuxFiles.headerOf(commit.stdout)
    done["rk_err"]?.let { return FileTransfer.Failed(it) }
    if (commit.exitCode != 0) return FileTransfer.Failed("write_failed")
    return FileTransfer.Written(real, done["rk_size"]?.toLongOrNull() ?: bytes.size.toLong())
}

private fun transferFailure(failed: FileTransfer.Failed, path: String): List<UIMessagePart> =
    failed.capture?.let { captureFailure(it) }
        ?: errorPart(failed.error, buildMap { put("path", path); failed.detail?.let { put("detail", it) } })

private fun errorPart(error: String, extra: Map<String, String> = emptyMap()) = listOf(
    UIMessagePart.Text(
        buildJsonObject {
            put("error", error)
            extra.forEach { (k, v) -> put(k, v) }
        }.toString()
    )
)

/** Shared pre-flight: Termux installed and RUN_COMMAND granted, else a recoverable error. */
private fun termuxNotReady(context: Context): List<UIMessagePart>? = when (TermuxIntegration.state(context)) {
    TermuxIntegration.State.NOT_INSTALLED -> errorPart("termux_not_installed")
    TermuxIntegration.State.NO_PERMISSION -> errorPart(
        "termux_permission_not_granted",
        mapOf("recovery" to "Toggle Termux on in Assistant -> Local tools so the permission dialog appears."),
    )
    TermuxIntegration.State.READY -> null
}

private suspend fun runScript(context: Context, script: String, args: List<String>): CaptureResult =
    runCommandCapture(
        ctx = context,
        executable = "$TERMUX_BIN/bash",
        arguments = arrayOf("-c", script, "rikkahub", *args.toTypedArray()),
        workingDir = TERMUX_HOME,
    )

internal fun scriptRunner(context: Context): TermuxScriptRunner = { script, args -> runScript(context, script, args) }

private fun captureFailure(result: CaptureResult): List<UIMessagePart>? = when (result) {
    is CaptureResult.Success -> null
    CaptureResult.Timeout -> errorPart("timeout", mapOf("recovery" to TermuxAdvice.NO_ANSWER))
    CaptureResult.ExternalAppsOff -> errorPart("termux_external_apps_off", mapOf("recovery" to TermuxAdvice.EXTERNAL_APPS_OFF))
    CaptureResult.Denied -> errorPart("termux_permission_denied", mapOf("recovery" to TermuxAdvice.NO_PERMISSION))
    is CaptureResult.OtherError -> errorPart("termux_run_failed", mapOf("reason" to result.message))
}

private fun pathArg(input: kotlinx.serialization.json.JsonElement): String? =
    ((input as? kotlinx.serialization.json.JsonObject)?.get("path") as? kotlinx.serialization.json.JsonPrimitive)
        ?.contentOrNull?.takeIf { it.isNotBlank() }

fun termuxReadFileTool(context: Context): Tool = Tool(
    name = "termux_read_file",
    parallelSafe = true,
    description = "Read a text file in Termux (your phone's real Linux environment) by line range, " +
        "without the shell output cap. Paths: absolute, ~/..., or relative to Termux home. Returns the " +
        "lines, the file's total line count and next_from_line when more remains - page with from_line. " +
        "Key and credential files (.ssh, .env, *.pem, ...) are refused. Files inside Termux home read " +
        "without asking; anywhere else (shared storage, ~/storage) asks the user first.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("path", buildJsonObject { put("type", "string"); put("description", "File path") })
                put("from_line", buildJsonObject { put("type", "integer"); put("description", "First line, 1-based (default 1)") })
                put("max_lines", buildJsonObject {
                    put("type", "integer")
                    put("description", "Lines to return (default ${TermuxFiles.DEFAULT_MAX_LINES}, also capped at ${TermuxFiles.READ_MAX_BYTES} bytes)")
                })
            },
            required = listOf("path"),
        )
    },
    // Termux can read the phone's shared storage; Axon's own read_file asks there, so this does too.
    needsApproval = { input -> pathArg(input)?.let { !TermuxFiles.insideHome(it) } ?: false },
    execute = { input ->
        val raw = pathArg(input) ?: return@Tool errorPart("path_required")
        val path = TermuxFiles.resolve(raw)
        if (TermuxFiles.isCredentialPath(path)) return@Tool errorPart("credential_path_refused", mapOf("path" to path))
        termuxNotReady(context)?.let { return@Tool it }
        val from = (input.jsonObject["from_line"]?.jsonPrimitive?.intOrNull ?: 1).coerceAtLeast(1)
        val max = (input.jsonObject["max_lines"]?.jsonPrimitive?.intOrNull ?: TermuxFiles.DEFAULT_MAX_LINES).coerceIn(1, 5_000)
        val result = runScript(
            context,
            TermuxFiles.READ_SCRIPT,
            listOf(path, from.toString(), max.toString(), TermuxFiles.READ_MAX_BYTES.toString()),
        )
        captureFailure(result)?.let { return@Tool it }
        if (TermuxFiles.readsCredential((result as CaptureResult.Success).stdout)) {
            return@Tool errorPart("credential_path_refused", mapOf("path" to path))
        }
        // Wave 1, B4: a path that leads into his shared storage (a link under $PREFIX/tmp, say)
        // without having asked as storage is refused; the content read is dropped.
        TermuxFiles.storageRefusal(raw, result.stdout)?.let { code ->
            return@Tool errorPart(code, mapOf("path" to path, "real_path" to TermuxFiles.headerOf(result.stdout)["rk_real"].orEmpty()))
        }
        // A read inside home ran without asking; a link that leads out of home must not.
        val real = result.stdout.lineSequence().firstOrNull { it.startsWith("rk_real=") }?.removePrefix("rk_real=")?.trim()
        if (TermuxFiles.insideHome(path) && real != null && !TermuxFiles.insideHome(real)) {
            return@Tool errorPart("resolves_outside_home", mapOf("path" to path, "real_path" to real))
        }
        val page = TermuxFiles.parseRead(result.stdout).getOrElse {
            return@Tool errorPart(it.message ?: "read_failed", mapOf("path" to path))
        }.let { page -> page.copy(text = TermuxFiles.maskRcSecretsFor(path, real, page.text)) }
        val returned = if (page.text.isEmpty()) 0 else page.text.trimEnd('\n').count { it == '\n' } + 1
        val last = from + returned - 1
        listOf(
            UIMessagePart.Text(
                buildJsonObject {
                    put("path", path)
                    put("from_line", from)
                    put("to_line", last)
                    put("total_lines", page.totalLines)
                    put("size_bytes", page.sizeBytes)
                    if (page.lineTruncated) {
                        // One line longer than the page: say so rather than let it read as whole.
                        put("line_truncated", true)
                        put("note", "Line $last is longer than ${TermuxFiles.READ_MAX_BYTES} bytes and was cut; read it with termux_run_command (e.g. cut -c or fold) if you need the rest.")
                    }
                    if (last < page.totalLines) put("next_from_line", last + 1)
                    put("text", page.text)
                }.toString()
            )
        )
    },
)

fun termuxWriteFileTool(
    context: Context,
    invocation: me.rerere.rikkahub.data.ai.tools.ToolInvocationContext =
        me.rerere.rikkahub.data.ai.tools.ToolInvocationContext.EMPTY,
): Tool = Tool(
    name = "termux_write_file",
    description = "Write a UTF-8 text file in Termux, creating folders as needed. Replaces the file " +
        "atomically, or appends with append=true. Content is passed safely - no shell quoting. Up to " +
        "${TermuxFiles.WRITE_MAX_BYTES / 1000} KB per call. Credential files are refused.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("path", buildJsonObject { put("type", "string"); put("description", "File path") })
                put("text", buildJsonObject { put("type", "string"); put("description", "File content") })
                put("append", buildJsonObject { put("type", "boolean"); put("description", "Append instead of replacing (default false)") })
            },
            required = listOf("path", "text"),
        )
    },
    needsApproval = { true },
    execute = { input ->
        val raw = pathArg(input) ?: return@Tool errorPart("path_required")
        val path = TermuxFiles.resolve(raw)
        if (TermuxFiles.isCredentialPath(path)) return@Tool errorPart("credential_path_refused", mapOf("path" to path))
        val text = input.jsonObject["text"]?.jsonPrimitive?.contentOrNull ?: return@Tool errorPart("text_required")
        if (TermuxFiles.carriesMask(text)) return@Tool errorPart("masked_value_in_content", mapOf("path" to path))
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size > TermuxFiles.WRITE_MAX_BYTES) {
            return@Tool errorPart("too_large", mapOf("max_bytes" to TermuxFiles.WRITE_MAX_BYTES.toString()))
        }
        termuxNotReady(context)?.let { return@Tool it }
        val append = input.jsonObject["append"]?.jsonPrimitive?.booleanOrNull == true
        val run = scriptRunner(context)
        // What was there before, for the Undo button (not in incognito; small files only).
        // Over RUN_COMMAND each 36 KB is a round trip: keep it to two there.
        val keepUpTo = if (TermuxBridge.isConnected) TermuxUndo.MAX_FILE_BYTES else TermuxUndo.MAX_FILE_BYTES_SLOW
        val before = if (invocation.isEphemeral) null else readTermuxBytes(run, path, keepUpTo.toLong())
        val written = writeTermuxBytes(
            run, path, bytes, append,
            refuse = TermuxFiles::isCredentialPath,
            refuseWith = { real -> TermuxFiles.realPathRefusal(raw, real) ?: TermuxFiles.startupRefusal(raw, real) },
        )
        if (written is FileTransfer.Failed) return@Tool transferFailure(written, path)
        written as FileTransfer.Written
        val undoId = when (before) {
            is FileTransfer.Read -> TermuxUndo.recordFile(context, written.realPath, before.bytes, if (append) before.bytes + bytes else bytes)
            is FileTransfer.Failed -> if (before.error == "not_found" && !append) TermuxUndo.recordFile(context, written.realPath, null, bytes) else null
            else -> null
        }
        listOf(
            UIMessagePart.Text(
                buildJsonObject {
                    put("path", path)
                    if (written.realPath != path) put("real_path", written.realPath)
                    put("bytes_written", bytes.size)
                    put("append", append)
                    undoId?.let { put("undo_id", it) }
                    // Termux checked the bytes against their checksum before moving them into place.
                }.withEffect(ToolEffect.VERIFIED).toString()
            )
        )
    },
)

fun termuxEditFileTool(
    context: Context,
    invocation: me.rerere.rikkahub.data.ai.tools.ToolInvocationContext =
        me.rerere.rikkahub.data.ai.tools.ToolInvocationContext.EMPTY,
): Tool = Tool(
    name = "termux_edit_file",
    description = "Edit a text file in Termux by exact text replacement: old_text must match exactly once " +
        "(or set replace_all). Safer than rewriting the whole file. Files up to " +
        "${TermuxFiles.EDIT_MAX_BYTES / 1000} KB. Credential files are refused.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("path", buildJsonObject { put("type", "string"); put("description", "File path") })
                put("old_text", buildJsonObject { put("type", "string"); put("description", "Exact text to replace") })
                put("new_text", buildJsonObject { put("type", "string"); put("description", "Replacement text") })
                put("replace_all", buildJsonObject { put("type", "boolean"); put("description", "Replace every match (default false)") })
            },
            required = listOf("path", "old_text", "new_text"),
        )
    },
    needsApproval = { true },
    execute = { input ->
        val raw = pathArg(input) ?: return@Tool errorPart("path_required")
        val path = TermuxFiles.resolve(raw)
        if (TermuxFiles.isCredentialPath(path)) return@Tool errorPart("credential_path_refused", mapOf("path" to path))
        val oldText = input.jsonObject["old_text"]?.jsonPrimitive?.contentOrNull ?: return@Tool errorPart("old_text_required")
        val newText = input.jsonObject["new_text"]?.jsonPrimitive?.contentOrNull ?: return@Tool errorPart("new_text_required")
        if (TermuxFiles.carriesMask(newText)) return@Tool errorPart("masked_value_in_content", mapOf("path" to path))
        val replaceAll = input.jsonObject["replace_all"]?.jsonPrimitive?.booleanOrNull == true
        termuxNotReady(context)?.let { return@Tool it }
        val run = scriptRunner(context)
        val read = readTermuxBytes(run, path, TermuxFiles.EDIT_MAX_BYTES.toLong())
        if (read is FileTransfer.Failed) return@Tool transferFailure(read, path)
        read as FileTransfer.Read
        if (TermuxFiles.isCredentialPath(read.realPath)) {
            return@Tool errorPart("credential_path_refused", mapOf("path" to path))
        }
        // Wave 1, B4: decided on where the file really is, like termux_read_file.
        (TermuxFiles.realPathRefusal(raw, read.realPath) ?: TermuxFiles.startupRefusal(raw, read.realPath))?.let { code ->
            return@Tool errorPart(code, mapOf("path" to path, "real_path" to read.realPath))
        }
        val original = read.bytes
        if (original.any { it == 0.toByte() }) return@Tool errorPart("binary_file", mapOf("path" to path))
        val edited = when (val outcome = TermuxFiles.applyEdit(original.toString(Charsets.UTF_8), oldText, newText, replaceAll)) {
            is TermuxFiles.EditOutcome.Refused -> return@Tool errorPart(outcome.reason, mapOf("path" to path))
            is TermuxFiles.EditOutcome.Edited -> outcome
        }
        val bytes = edited.text.toByteArray(Charsets.UTF_8)
        val written = writeTermuxBytes(
            run, path, bytes, append = false,
            refuse = TermuxFiles::isCredentialPath,
            refuseWith = { real -> TermuxFiles.realPathRefusal(raw, real) ?: TermuxFiles.startupRefusal(raw, real) },
        )
        if (written is FileTransfer.Failed) return@Tool transferFailure(written, path)
        val undoId = if (invocation.isEphemeral || written !is FileTransfer.Written) null
        else TermuxUndo.recordFile(context, written.realPath, original, bytes)
        listOf(
            UIMessagePart.Text(
                buildJsonObject {
                    put("path", path)
                    put("replacements", edited.replacements)
                    put("bytes", bytes.size)
                    undoId?.let { put("undo_id", it) }
                    // Termux checked the bytes against their checksum before moving them into place.
                }.withEffect(ToolEffect.VERIFIED).toString()
            )
        )
    },
)
