package me.rerere.rikkahub.data.ai.tools.local

import java.util.UUID

/**
 * Every Termux call runs as its own process group, recorded under a run folder, so it can be
 * stopped: Termux's own kill reaches one pid, and a pipeline or a script's children used to keep
 * running after Stop or a timeout, unseen. Pure script builders; the callers dispatch them.
 */
internal object TermuxRuns {
    const val DIR = "$TERMUX_HOME/.axon/runs"

    private val SAFE_ID = Regex("[A-Za-z0-9_-]{1,64}")

    fun newRunId(): String = "r_" + UUID.randomUUID().toString().replace("-", "").take(12)

    fun dirFor(runId: String, baseDir: String = DIR): String {
        require(SAFE_ID.matches(runId)) { "unsafe run id" }
        return "$baseDir/$runId"
    }

    /**
     * The `bash -c` script every call runs under, with the caller's executable in `$0` and its
     * arguments in `$@`.
     * - stdin is /dev/null: Termux leaves it open, so a prompt (`[Y/n]`, a password) used to wait
     *   for the whole timeout and then keep the process alive.
     * - `set -m` puts the command in its own process group, whose id goes to `<run>/pgid`, so
     *   [killScript] can end it with every child.
     * - The leader's start time goes to `<run>/start`, so a later kill can tell the group from an
     *   unrelated process that reused its id (after Termux was killed, or a reboot).
     * - The run folder is removed once the whole group has ended. A command that backgrounds a child
     *   (`server &`) keeps it, so the child can still be stopped.
     * - [marker] is printed last, whatever the exit status, so the completion broadcast can be told
     *   from Termux's start acknowledgement.
     */
    fun wrapperScript(runId: String, marker: String, baseDir: String = DIR): String {
        val d = TermuxSessionLog.shellWord(dirFor(runId, baseDir))
        return "d=$d; mkdir -p \"\$d\" 2>/dev/null; set -m; " +
            "\"\$0\" \"\$@\" </dev/null & p=\$!; echo \"\$p\" > \"\$d/pgid\" 2>/dev/null; " +
            "$START_OF_P > \"\$d/start\" 2>/dev/null; " +
            "wait \"\$p\"; ec=\$?; kill -0 -\"\$p\" 2>/dev/null || rm -rf \"\$d\"; printf '\\n%s' '$marker'; exit \$ec"
    }

    /**
     * End the run's whole process group: TERM, up to two seconds to exit, then KILL. Prints
     * `rk_killed`, `rk_gone` (already finished) or `rk_unknown` (no such run).
     */
    fun killScript(runId: String, baseDir: String = DIR): String {
        val d = TermuxSessionLog.shellWord(dirFor(runId, baseDir))
        // A leader whose id now belongs to a process with another start time is not ours: never
        // signal it. Only the group is signalled, never a bare pid. A killed run never reaches its
        // own wake-lock release, so every way out releases it here.
        return "d=$d; $ALIVE_FN had=0; [ -e \"\$d/wake\" ] && had=1; " +
            "axout() { rm -rf \"\$d\"; ${releaseWakeScript("\"\${d%/*}\"")}echo \"\$1\"; exit 0; }; " +
            "g=\$(cat \"\$d/pgid\" 2>/dev/null); [ -n \"\$g\" ] || { echo rk_unknown; exit 0; }; " +
            "s=\$(cat \"\$d/start\" 2>/dev/null); " +
            "if [ -n \"\$s\" ] && [ -r \"/proc/\$g/stat\" ] && [ \"\$(awk '{print \$22}' \"/proc/\$g/stat\" 2>/dev/null)\" != \"\$s\" ]; " +
            "then axout rk_gone; fi; " +
            "kill -0 -- -\"\$g\" 2>/dev/null || axout rk_gone; " +
            "kill -TERM -- -\"\$g\" 2>/dev/null; i=0; " +
            "while kill -0 -- -\"\$g\" 2>/dev/null && [ \$i -lt 20 ]; do sleep 0.1; i=\$((i+1)); done; " +
            "kill -KILL -- -\"\$g\" 2>/dev/null; axout rk_killed"
    }

    /**
     * Shell function `axalive DIR`: true while the run in DIR is going - its process group has a
     * member, and its leader (when still there) is the process recorded at the start, not a later
     * one that reused the id.
     */
    const val ALIVE_FN = "axalive() { local g s; g=\$(cat \"\$1/pgid\" 2>/dev/null); [ -n \"\$g\" ] || return 1; " +
        "kill -0 -- -\"\$g\" 2>/dev/null || return 1; s=\$(cat \"\$1/start\" 2>/dev/null); " +
        "[ -z \"\$s\" ] || [ ! -r \"/proc/\$g/stat\" ] || [ \"\$(awk '{print \$22}' \"/proc/\$g/stat\" 2>/dev/null)\" = \"\$s\" ]; }; "

    /**
     * Shell, needs [ALIVE_FN]: a run that takes the wake lock marks its folder with `wake`. When
     * `$had` is 1 (the caller just dropped a holder, or this finds a holder that died without
     * letting go - Stop, Android's process killer) and no holder is still alive, the lock is let go.
     * The user's own `termux-wake-lock` is never released by this. [runsDir] is a shell word.
     */
    fun releaseWakeScript(runsDir: String): String =
        "o=0; for w in $runsDir/*/wake; do [ -e \"\$w\" ] || continue; x=\${w%/wake}; " +
            "if axalive \"\$x\"; then o=1; else rm -f \"\$w\"; had=1; fi; done; " +
            "[ \"\$had\" = 1 ] && [ \$o = 0 ] && command -v termux-wake-unlock >/dev/null 2>&1 && termux-wake-unlock >/dev/null 2>&1; "

    /** Termux returns at most 100K characters; a kept run's start and end stay well under it. */
    private const val KEPT_TOTAL_MAX = 90_000

    /** The line between a kept run's stdout and stderr; random per run, so no output can fake it. */
    fun keptErrLine(runId: String): String = "AXONKEPT_ERR_$runId"

    /**
     * Like [wrapperScript], but the whole output is kept in `<run>/out` and `<run>/err` (for
     * `exec_job_read`), and the script prints only a header (`AXONKEPT|outBytes|errBytes|exit`),
     * the start and end of stdout within [maxOut] bytes, `AXONKEPT_ERR`, and the same of stderr
     * within [maxErr]. What comes back always fits Termux's result, so its 100K cut, which drops the
     * start of a stream, never applies; nothing is lost, and the folder stays until cleanup.
     */
    fun keptWrapperScript(
        runId: String,
        marker: String,
        maxOut: Int,
        maxErr: Int,
        baseDir: String = DIR,
        /** Runs (with `$ec`) at the end when the capture gave up first and marked the run `detached`. */
        onDetachedEnd: String? = null,
    ): String {
        val d = TermuxSessionLog.shellWord(dirFor(runId, baseDir))
        val out = maxOut.coerceIn(1_000, KEPT_TOTAL_MAX - 1_000)
        val err = maxErr.coerceIn(500, KEPT_TOTAL_MAX - out)
        // The wrapper's own stderr (bash's "Killed" when the command dies by a signal) would make
        // Termux return two streams and cut stdout to 50K, header first.
        return "exec 2>/dev/null; d=$d; mkdir -p \"\$d\" 2>/dev/null; set -m; " +
            "AXON_D=\"\$d\" \"\$0\" \"\$@\" </dev/null >\"\$d/out\" 2>\"\$d/err\" & p=\$!; echo \"\$p\" > \"\$d/pgid\" 2>/dev/null; " +
            "$START_OF_P > \"\$d/start\" 2>/dev/null; " +
            "wait \"\$p\"; ec=\$?; echo \"\$ec\" > \"\$d/exit\"; " +
            (onDetachedEnd?.let { "[ -e \"\$d/detached\" ] && { $it; }; " } ?: "") +
            "axcut() { s=\$(wc -c < \"\$1\"); h=\$((\$2 / 4)); t=\$((\$2 - h)); " +
            "if [ \"\$s\" -le \"\$2\" ]; then cat \"\$1\"; else head -c \"\$h\" \"\$1\"; " +
            "printf '\\n\u2026[%s bytes omitted]\u2026\\n' \$((s - h - t)); tail -c \"\$t\" \"\$1\"; fi; }; " +
            "printf 'AXONKEPT|%s|%s|%s\\n' \"\$(wc -c < \"\$d/out\")\" \"\$(wc -c < \"\$d/err\")\" \"\$ec\"; " +
            "axcut \"\$d/out\" $out; printf '\\n%s\\n' '${keptErrLine(runId)}'; axcut \"\$d/err\" $err; " +
            "printf '\\n%s' '$marker'; exit \$ec"
    }

    /** The whole of a kept run's output, header and both streams' start and end. */
    data class Kept(val stdout: String, val stderr: String, val stdoutBytes: Long, val stderrBytes: Long, val exitCode: Int?)

    /** Parse [keptWrapperScript]'s output (marker already stripped). Null when it has no header. */
    fun parseKept(stdout: String, runId: String): Kept? {
        val headEnd = stdout.indexOf('\n')
        if (headEnd < 0 || !stdout.startsWith("AXONKEPT|")) return null
        val fields = stdout.substring("AXONKEPT|".length, headEnd).split('|')
        val body = stdout.substring(headEnd + 1)
        val sep = "\n" + keptErrLine(runId) + "\n"
        val split = body.lastIndexOf(sep)
        val out = if (split >= 0) body.substring(0, split) else body
        val err = if (split >= 0) body.substring(split + sep.length) else ""
        return Kept(
            stdout = healCut(out),
            stderr = healCut(err.removeSuffix("\n")),
            stdoutBytes = fields.getOrNull(0)?.trim()?.toLongOrNull() ?: out.length.toLong(),
            stderrBytes = fields.getOrNull(1)?.trim()?.toLongOrNull() ?: err.length.toLong(),
            exitCode = fields.getOrNull(2)?.trim()?.toIntOrNull(),
        )
    }

    private val CUT_MARK = Regex("""\uFFFD*(\n\u2026\[\d+ bytes omitted]\u2026\n)\uFFFD*""")

    /** `head -c`/`tail -c` cut by bytes; drop the halves of a character they split at the cut. */
    fun healCut(text: String): String = CUT_MARK.replace(text, "$1")

    /** Where a kept run's whole stdout (or stderr) stays for exec_job_read. */
    fun outPath(runId: String, stream: String = "out"): String = "${dirFor(runId)}/$stream"

    /** The start time (field 22 of /proc/<pid>/stat) of `$p`: with the pid, the process's identity. */
    private const val START_OF_P = "awk '{print \$22}' \"/proc/\$p/stat\""

    /**
     * A detached job: the command runs in its own process group under `nohup`, output to [logPath],
     * and its exit status goes to `<run>/exit` before [onDone] (the finish broadcast) runs. The
     * signal follows the child, so an early `exit` or `set -e` in the command no longer skips it.
     * Prints the pid and the log path the job record keeps.
     */
    fun detachedScript(runId: String, command: String, logPath: String, onDone: String?, baseDir: String = DIR): String {
        val d = TermuxSessionLog.shellWord(dirFor(runId, baseDir))
        val log = TermuxSessionLog.shellWord(logPath)
        val logDir = TermuxSessionLog.shellWord(logPath.substringBeforeLast('/'))
        // A long job keeps the phone awake while it runs (Android otherwise freezes Termux with
        // the screen off). Its folder is marked as a holder; the lock is let go when the last
        // holder ends, here, in [killScript], or by the reconciler's cleanup for one that died.
        val wakeLock = "command -v termux-wake-lock >/dev/null 2>&1 && { : > \"\$d/wake\"; termux-wake-lock >/dev/null 2>&1; }; "
        val wakeUnlock = "had=0; [ -e \"\$d/wake\" ] && { rm -f \"\$d/wake\"; had=1; }; " +
            releaseWakeScript("\"\${d%/*}\"")
        val inner = "d=\$1; echo \$\$ > \"\$d/pgid\"; awk '{print \$22}' /proc/\$\$/stat > \"\$d/start\" 2>/dev/null; " +
            ALIVE_FN + wakeLock +
            "bash -c \"\$2\" </dev/null > \"\$3\" 2>&1; ec=\$?; " +
            "echo \$ec > \"\$d/exit\"; " + wakeUnlock + (onDone?.let { "$it; " } ?: "") + "exit \$ec"
        return "mkdir -p $d $logDir; set -m; " +
            "nohup bash -c ${TermuxSessionLog.shellWord(inner)} axon $d ${TermuxSessionLog.shellWord(command)} $log " +
            "</dev/null >/dev/null 2>&1 & echo \"rikkahub_bg_pid=\$!\"; echo \"rikkahub_bg_log=$logPath\""
    }

    /** A job handle that names a run folder rather than a bare pid. */
    fun handleFor(runId: String): String = "run:$runId"

    fun runIdOf(handle: String?): String? = handle?.removePrefix("run:")?.takeIf { handle.startsWith("run:") && SAFE_ID.matches(it) }
}

/**
 * What the model sees of a long stream: the start and the end, with the middle named. Errors are
 * usually at the end of a build log, and the old start-only cut dropped them. A quarter of the
 * budget goes to the head, the rest to the tail. Byte budgets; cuts never split a UTF-8 character.
 */
internal data class ModelCut(val text: String, val cut: Boolean, val omittedBytes: Int, val head: String)

internal fun cutForModel(text: String, maxBytes: Int): ModelCut {
    val total = text.toByteArray(Charsets.UTF_8).size
    if (total <= maxBytes) return ModelCut(text, cut = false, omittedBytes = 0, head = text)
    val head = takeFirstUtf8Bytes(text, maxBytes / 4)
    val tail = takeLastUtf8Bytes(text, maxBytes - maxBytes / 4)
    val omitted = total - head.toByteArray(Charsets.UTF_8).size - tail.toByteArray(Charsets.UTF_8).size
    return ModelCut("$head\n…[$omitted bytes omitted]…\n$tail", cut = true, omittedBytes = omitted, head = head)
}

/**
 * Termux's error bundle, read for its real cause. Its "requires `allow-external-apps`" text used to
 * fall through to a generic failure, while every timeout was blamed on that setting instead.
 */
internal fun classifyTermuxError(errCode: Int, errMsg: String): CaptureResult = when {
    errMsg.contains("allow-external-apps", ignoreCase = true) -> CaptureResult.ExternalAppsOff
    errMsg.contains("PermissionDenied", ignoreCase = true) || errMsg.contains("not allowed", ignoreCase = true) ->
        CaptureResult.Denied
    else -> CaptureResult.OtherError("err=$errCode: $errMsg")
}

/** Android refused to start Termux's service from the background (a battery-restricted, idle Termux). */
internal fun isBackgroundStartBlocked(message: String?): Boolean =
    message != null && (message.contains("app is in background", ignoreCase = true) ||
        message.contains("Not allowed to start service", ignoreCase = true))

internal object TermuxAdvice {
    const val INSTALL = "Install Termux from F-Droid (https://f-droid.org/packages/com.termux/) or GitHub " +
        "(https://github.com/termux/termux-app/releases). Not the Google Play build: it cannot take commands " +
        "from other apps. Add-ons such as Termux:API must come from the same source as Termux."
    const val EXTERNAL_APPS_OFF = "Termux refuses commands from other apps. In Termux run: " +
        "mkdir -p ~/.termux && echo 'allow-external-apps=true' >> ~/.termux/termux.properties && termux-reload-settings"
    const val NO_PERMISSION = "Axon lacks the Run commands in Termux permission. Turn Termux on in Assistant -> " +
        "Local tools and allow the permission when Android asks."
    const val NO_ANSWER = "Termux did not answer. Open the Termux app once, and set its battery use to " +
        "Unrestricted (App info -> Battery) so Android does not stop it in the background."
    const val BACKGROUND_BLOCKED = "Android would not start Termux in the background. Open the Termux app once, " +
        "and set its battery use to Unrestricted (App info -> Battery), then retry."
}
