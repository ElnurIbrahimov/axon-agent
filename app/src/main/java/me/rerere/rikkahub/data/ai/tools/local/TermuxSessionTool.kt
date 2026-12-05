package me.rerere.rikkahub.data.ai.tools.local

import me.rerere.rikkahub.data.ai.tools.withEffectField
import me.rerere.rikkahub.data.ai.tools.withEffect
import android.content.Context
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.HardlineCommandGuard
import me.rerere.rikkahub.data.preferences.TermuxRuntime
import java.util.UUID

internal const val TERMUX_BIN = "/data/data/com.termux/files/usr/bin"
internal const val TERMUX_HOME = "/data/data/com.termux/files/home"

private const val DEFAULT_COLS = 200
private const val DEFAULT_ROWS = 50
private const val DEFAULT_READ_LINES = 200
// 2026-10-29 P3 - log reads default smaller than pane reads: a line range is pageable, so the model
// asks for more when it needs more, and each page costs tokens either way.
private const val DEFAULT_LOG_LINES = 120
private const val MAX_LOG_LINES = 1_000
private const val DEFAULT_TIMEOUT_S = 20
private const val MAX_TIMEOUT_S = 600
private const val SETTLE_MS = 600L
private const val POLL_INTERVAL_MS = 200L
private const val MAX_SESSIONS = 8
private const val TMUX_OP_TIMEOUT_MS = 8_000L
private const val INSTALL_TIMEOUT_MS = 180_000L
// Idle sessions are never explicitly killed by the model, so they would otherwise pin the
// MAX_SESSIONS budget forever. Reap any rk_ session whose tmux session_activity is older than
// this before enforcing the slot cap. 6h is long enough to leave a genuinely in-use shell
// (ssh, a REPL, a watched build) alone while clearing forgotten ones.
private const val SESSION_TTL_MS = 6L * 60 * 60 * 1000

// 2026-10-29 P1 - the pane's own opinion about whether the command finished.
//
// Without this, "done" was inferred from the screen not changing for SETTLE_MS: a compile that
// prints nothing for 30s read as finished, and a command that exited non-zero looked identical to
// one that succeeded. tmux knows the truth (`pane_dead`, `pane_dead_status`), it was simply never
// asked. The marker keeps the status line separable from the pane text when both ride one call.
private const val STATUS_MARKER = "RKSTATUS|"
private const val SEQ0_MARKER = "RKSEQ0|"

/** Split the prompt count read before a batched send off its output. Pure. */
internal fun splitSeq0(stdout: String): Pair<Long?, String> {
    val lines = stdout.split('\n')
    val idx = lines.indexOfFirst { it.startsWith(SEQ0_MARKER) }
    if (idx < 0) return null to stdout
    val seq = lines[idx].removePrefix(SEQ0_MARKER).trim().toLongOrNull()
    return seq to lines.filterIndexed { i, _ -> i != idx }.joinToString("\n")
}

/**
 * 2026-10-29 P1 - what tmux itself says about the pane.
 *
 * [exitCode] is null when tmux reports no status (a live pane, or an old tmux that does not
 * understand `pane_dead_status`). Null is reported as null - a fabricated 0 would be the same class
 * of lie this whole change exists to remove.
 */
internal data class PaneStatus(
    val dead: Boolean,
    val exitCode: Int?,
    val command: String?,
    /** How many times the prompt has come back (the session shell's hook); null without the hook. */
    val seq: Long? = null,
    /** The last finished command's exit status, from the same hook. */
    val promptExitCode: Int? = null,
) {
    companion object {
        val ALIVE = PaneStatus(dead = false, exitCode = null, command = null)
    }
}

/** Parse one `RKSTATUS|dead|exit|command` line. Null when the line is not a status line at all. */
internal fun parsePaneStatusLine(line: String): PaneStatus? {
    if (!line.startsWith(STATUS_MARKER)) return null
    val fields = line.removePrefix(STATUS_MARKER).split('|')
    if (fields.size < 2) return null
    return PaneStatus(
        dead = fields[0].trim() == "1",
        exitCode = fields[1].trim().toIntOrNull(),
        command = fields.getOrNull(2)?.trim()?.takeIf { it.isNotEmpty() },
        seq = fields.getOrNull(3)?.trim()?.toLongOrNull(),
        promptExitCode = fields.getOrNull(4)?.trim()?.toIntOrNull(),
    )
}

/**
 * Split a combined `capture-pane ; display-message` output into (pane text, status).
 *
 * The status is the LAST marker line: the display-message command always runs last, so a pane that
 * happens to print the marker itself cannot shadow the real one. A missing marker degrades to
 * [PaneStatus.ALIVE] with the whole output as pane text - a session we cannot ask is treated as
 * running, which is the safe direction (the poll then falls back to settle semantics).
 */
internal fun splitCaptureAndStatus(stdout: String): Pair<String, PaneStatus> {
    val lines = stdout.split('\n')
    val idx = lines.indexOfLast { it.startsWith(STATUS_MARKER) }
    if (idx < 0) return stdout to PaneStatus.ALIVE
    val status = parsePaneStatusLine(lines[idx]) ?: PaneStatus.ALIVE
    return lines.subList(0, idx).joinToString("\n") to status
}

/** Builds the argv passed to the tmux executable for each session operation. Pure. */
internal object TmuxOps {
    fun sessionName(userName: String?): String {
        val suffix = userName?.takeIf { it.isNotBlank() }
            ?.replace(Regex("[^A-Za-z0-9_]"), "_")
            ?.take(24)
        val id = UUID.randomUUID().toString().take(8)
        return if (suffix.isNullOrBlank()) "rk_$id" else "rk_${suffix}_$id"
    }

    // 2026-10-29 P1 - `remain-on-exit on` is load-bearing, not cosmetic: without it tmux destroys
    // the pane the moment the command exits, so `pane_dead_status` is unreadable and exit codes are
    // impossible to obtain at all. With it, a finished command leaves a dead pane that still answers
    // `display-message`, and the TTL reaper cleans it up like any other idle session.
    fun startArgv(session: String, cols: Int, rows: Int): Array<String> = arrayOf(
        "new-session", "-d", "-s", session, "-x", cols.toString(), "-y", rows.toString(),
        // The session shell carries the prompt hook, so a typed command's end and exit status are
        // known (TermuxSessionWait).
        TermuxSessionWait.SESSION_SHELL,
        ";",
        "set-option", "-w", "-t", session, "remain-on-exit", "on",
    )

    // -l sends the text literally (no tmux key-name interpretation); -- ends option parsing.
    fun sendTextArgv(session: String, text: String): Array<String> =
        arrayOf("send-keys", "-t", session, "-l", "--", text)

    // Each element is a tmux key name (e.g. "C-c", "Enter", "Up", "Tab").
    fun sendKeysArgv(session: String, keys: List<String>): Array<String> =
        (listOf("send-keys", "-t", session) + keys).toTypedArray()

    fun enterArgv(session: String): Array<String> =
        arrayOf("send-keys", "-t", session, "Enter")

    fun capturePaneArgv(session: String, lines: Int): Array<String> =
        arrayOf("capture-pane", "-t", session, "-p", "-S", "-${lines.coerceAtLeast(0)}")

    /**
     * 2026-10-29 P1 - one broadcast instead of two per read: capture AND ask for the pane status in
     * a single tmux invocation. Both commands print to stdout, in order, which is what
     * [splitCaptureAndStatus] relies on.
     */
    fun captureWithStatusArgv(session: String, lines: Int): Array<String> =
        capturePaneArgv(session, lines) +
            arrayOf(";") +
            arrayOf(
                "display-message", "-p", "-t", session,
                STATUS_MARKER + "#{pane_dead}|#{pane_dead_status}|#{pane_current_command}|#{@axon_seq}|#{@axon_ec}",
            )

    /**
     * 2026-10-29 P1 - the whole "say something and look" operation in one invocation: type the
     * text, press Enter, capture. Four broadcasts (send / keys / enter / capture) became one, which
     * is most of the felt latency of driving an interactive program.
     */
    fun sendAndCaptureArgv(
        session: String,
        text: String?,
        keys: List<String>,
        enter: Boolean,
        lines: Int,
    ): Array<String> = buildList {
        // The prompt count before the input, so the end of the command it starts is recognised.
        addAll(listOf("display-message", "-p", "-t", session, SEQ0_MARKER + "#{@axon_seq}", ";"))
        // Composed from the single-command builders on purpose: the `-l --` quoting rule lives in
        // exactly one place, so the batched form cannot drift from the individual one.
        if (!text.isNullOrEmpty()) {
            addAll(sendTextArgv(session, text).toList())
            add(";")
        }
        if (keys.isNotEmpty()) {
            addAll(sendKeysArgv(session, keys).toList())
            add(";")
        }
        if (enter) {
            addAll(enterArgv(session).toList())
            add(";")
        }
        addAll(captureWithStatusArgv(session, lines).toList())
    }.toTypedArray()

    /**
     * 2026-10-29 P3 - start recording the session to a file. `-o` means "only if no pipe is open",
     * so re-issuing is harmless. The command runs through sh (tmux's own contract), which is why
     * `mkdir -p` can ride along: one invocation, no extra broadcast, and the directory always
     * exists before `cat` opens the file.
     */
    fun pipePaneArgv(session: String): Array<String> = arrayOf(
        "pipe-pane", "-o", "-t", session,
        "mkdir -p ${TermuxSessionLog.shellWord(TermuxSessionLog.DIR)} && " +
            "exec cat >> ${TermuxSessionLog.shellWord(TermuxSessionLog.pathFor(session))}",
    )

    fun killArgv(session: String): Array<String> =
        arrayOf("kill-session", "-t", session)

    fun listArgv(): Array<String> =
        arrayOf("list-sessions", "-F", "#{session_name}\t#{session_created}\t#{session_activity}")
}

internal data class PaneSample(val elapsedMs: Long, val content: String)

internal sealed interface PollResult {
    data object Continue : PollResult
    data class Done(
        val reason: Reason,
        val content: String,
        /** 2026-10-29 P1 - tmux's own exit status, when [Reason.EXITED] carried one. */
        val exitCode: Int? = null,
    ) : PollResult
    enum class Reason { SETTLED, MATCHED, TIMEOUT, EXITED }
}

/** Regex match with substring fallback when the pattern is not a valid regex. */
internal fun waitForMatches(pane: String, pattern: String): Boolean {
    if (pattern.isEmpty()) return false
    val rx = runCatching { Regex(pattern) }.onFailure { me.rerere.rikkahub.data.ai.tools.logReadbackFailure(it) }.getOrNull()
    return if (rx != null) rx.containsMatchIn(pane) else pane.contains(pattern)
}

/**
 * Decide whether the polling loop should stop, given every pane snapshot taken so far
 * (chronological, each with its elapsed time since the send). Order of precedence:
 * wait_for match, then settle (screen unchanged for >= settleMs), then timeout.
 */
internal fun evaluatePoll(
    samples: List<PaneSample>,
    settleMs: Long,
    timeoutMs: Long,
    waitFor: String?,
    /**
     * 2026-10-29 P1 - what tmux says about the pane, when the caller could ask. A dead pane is
     * terminal truth and outranks everything: a command that exited is finished even if the screen
     * changed a moment ago, and its exit status is the answer the caller actually needs.
     */
    status: PaneStatus? = null,
    /**
     * 2026-10-29 P1 - wait for the process to end rather than for the screen to stop moving. Settle
     * is a guess that a quiet screen means quiet work; it is wrong for a silent build and for any
     * program that waits on a prompt without redrawing.
     */
    waitForExit: Boolean = false,
): PollResult {
    val cur = samples.lastOrNull() ?: return PollResult.Continue
    if (status?.dead == true) {
        return PollResult.Done(PollResult.Reason.EXITED, cur.content, status.exitCode)
    }
    if (!waitFor.isNullOrEmpty() && waitForMatches(cur.content, waitFor)) {
        return PollResult.Done(PollResult.Reason.MATCHED, cur.content)
    }
    var stableSince = cur.elapsedMs
    for (i in samples.indices.reversed()) {
        if (samples[i].content == cur.content) stableSince = samples[i].elapsedMs else break
    }
    if (!waitForExit && samples.size >= 2 && cur.elapsedMs - stableSince >= settleMs) {
        return PollResult.Done(PollResult.Reason.SETTLED, cur.content)
    }
    if (cur.elapsedMs >= timeoutMs) {
        return PollResult.Done(PollResult.Reason.TIMEOUT, cur.content)
    }
    return PollResult.Continue
}

internal data class TmuxSessionInfo(val name: String, val created: Long, val lastActivity: Long)

internal fun parseSessions(stdout: String, prefix: String = "rk_"): List<TmuxSessionInfo> =
    stdout.lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .mapNotNull { line ->
            val parts = line.split('\t')
            if (parts.size < 3 || !parts[0].startsWith(prefix)) return@mapNotNull null
            TmuxSessionInfo(
                name = parts[0],
                created = parts[1].toLongOrNull() ?: 0L,
                lastActivity = parts[2].toLongOrNull() ?: 0L,
            )
        }.toList()

/** Sessions whose last tmux activity is older than [ttlMs] relative to [nowEpochSecs]. Pure. */
internal fun staleSessionsToReap(
    sessions: List<TmuxSessionInfo>,
    nowEpochSecs: Long,
    ttlMs: Long,
): List<TmuxSessionInfo> {
    val cutoffSecs = nowEpochSecs - ttlMs / 1000
    // session_activity is epoch seconds; treat a 0/unparsed activity as not-stale so a session
    // with a malformed timestamp is never reaped out from under an active user.
    return sessions.filter { it.lastActivity in 1 until cutoffSecs }
}

/**
 * True when tmux answered that the session no longer exists. tmux reports that as a normal run
 * with exit 1 and the message on stderr, not as a Termux error, so checking only for an error
 * result missed it: after a reboot a gone session read as alive, with an empty screen.
 */
internal fun sessionGone(result: CaptureResult): Boolean = when (result) {
    is CaptureResult.Success -> (result.exitCode ?: 0) != 0 && isSessionNotFound(result.stderr + "\n" + result.stdout)
    is CaptureResult.OtherError -> isSessionNotFound(result.message)
    else -> false
}

internal fun isSessionNotFound(stderr: String): Boolean {
    val s = stderr.lowercase()
    return s.contains("can't find session") ||
        s.contains("no server running") ||
        s.contains("session not found") ||
        s.contains("no current session")
}

internal suspend fun tmux(context: Context, argv: Array<String>, timeoutMs: Long = TMUX_OP_TIMEOUT_MS): CaptureResult =
    runCommandCapture(context, "$TERMUX_BIN/tmux", argv, TERMUX_HOME, timeoutMs)

/** Ensure tmux is installed; auto-install on first use. Returns null on success, an error string otherwise. */
private suspend fun ensureTmux(context: Context): String? {
    val check = runCommandCapture(context, "$TERMUX_BIN/sh", arrayOf("-c", "command -v tmux"), TERMUX_HOME, TMUX_OP_TIMEOUT_MS)
    if (check is CaptureResult.Success && check.stdout.isNotBlank()) return null
    // The install can run for the full INSTALL_TIMEOUT_MS (~180s). Keep the bound but surface
    // each outcome distinctly instead of silently blocking ~3 min and then reporting a generic
    // failure: a Denied means the permission path, a Timeout means the install is still going
    // (network / large download) so the caller can tell the user to retry shortly.
    // Never killed on timeout: cutting dpkg off mid-install can leave its database locked.
    val install = runCommandCapture(context, "$TERMUX_BIN/bash", arrayOf("-c", "DEBIAN_FRONTEND=noninteractive pkg install -y tmux"), TERMUX_HOME, INSTALL_TIMEOUT_MS, killOnTimeout = false)
    if (install is CaptureResult.Denied) return "termux_permission_denied"
    if (install is CaptureResult.Timeout) return "tmux_installing"
    val recheck = runCommandCapture(context, "$TERMUX_BIN/sh", arrayOf("-c", "command -v tmux"), TERMUX_HOME, TMUX_OP_TIMEOUT_MS)
    return if (recheck is CaptureResult.Success && recheck.stdout.isNotBlank()) null else "tmux_install_failed"
}

/** 2026-10-29 P1 - `wait_for_exit` opt-in, shared by send and read. */
private fun resolveWaitForExit(input: JsonElement): Boolean =
    input.jsonObject["wait_for_exit"]?.jsonPrimitive?.booleanOrNull ?: false

private fun resolveTimeoutMs(input: JsonElement): Long {
    val raw = input.jsonObject["timeout_seconds"]?.jsonPrimitive?.intOrNull
    val secs = when {
        raw == null || raw == 0 -> DEFAULT_TIMEOUT_S
        else -> raw.coerceIn(1, MAX_TIMEOUT_S)
    }
    return secs.toLong() * 1000
}

/**
 * UTF-8 byte width of the Unicode code point [cp]. Used to budget truncation by bytes while
 * iterating code points (NOT chars): an astral char (emoji, some CJK) is a surrogate PAIR of
 * two Java chars but a single 4-byte UTF-8 sequence. Measuring per-char would count each
 * surrogate half separately — overshooting the budget ~2x and letting a cut fall between the
 * two halves, corrupting the very emoji this boundary-snapping is meant to protect.
 */
private fun utf8Width(cp: Int): Int = when {
    cp < 0x80 -> 1
    cp < 0x800 -> 2
    cp < 0x10000 -> 3
    else -> 4
}

/**
 * Keep at most [maxBytes] of UTF-8 from the end of [s], snapping the cut to a code-point
 * boundary so a multi-byte sequence (including a surrogate-pair emoji) is never split, which
 * would otherwise corrupt CJK / emoji output. Returns the whole string when it already fits.
 * Pure.
 */
internal fun takeLastUtf8Bytes(s: String, maxBytes: Int): String {
    if (maxBytes <= 0) return ""
    if (s.toByteArray(Charsets.UTF_8).size <= maxBytes) return s
    // Walk back from the end one code point at a time, counting its true UTF-8 width, until
    // adding one more would exceed the budget; the surviving slice is byte-bounded and aligned.
    var bytes = 0
    var i = s.length
    while (i > 0) {
        val cp = s.codePointBefore(i)
        val w = utf8Width(cp)
        if (bytes + w > maxBytes) break
        bytes += w
        i -= Character.charCount(cp)
    }
    return s.substring(i)
}

/**
 * Keep at most [maxBytes] of UTF-8 from the start of [s], snapping the cut to a code-point
 * boundary so a multi-byte sequence (including a surrogate-pair emoji) is never split. Returns
 * the whole string when it already fits. Pure. Counterpart to [takeLastUtf8Bytes] for
 * head-keeping truncation.
 */
internal fun takeFirstUtf8Bytes(s: String, maxBytes: Int): String {
    if (maxBytes <= 0) return ""
    if (s.toByteArray(Charsets.UTF_8).size <= maxBytes) return s
    var bytes = 0
    var i = 0
    while (i < s.length) {
        val cp = s.codePointAt(i)
        val w = utf8Width(cp)
        if (bytes + w > maxBytes) break
        bytes += w
        i += Character.charCount(cp)
    }
    return s.substring(0, i)
}

private fun truncateOut(s: String): String {
    // capture-pane emits the full terminal height, so the screen arrives padded with a wall
    // of blank lines below the cursor. Drop trailing blank lines so each read does not burn
    // tokens on empty padding.
    val trimmed = s.trimEnd('\n', ' ', '\t')
    val max = TermuxRuntime.maxStdoutBytes
    // Bound on UTF-8 bytes, not chars: maxStdoutBytes is a byte budget, and a char-count cut
    // would over- or under-shoot for multibyte text and could split a code point.
    return if (trimmed.toByteArray(Charsets.UTF_8).size > max) {
        takeLastUtf8Bytes(trimmed, max) + "\n…[older scrollback truncated]"
    } else {
        trimmed
    }
}

/**
 * True when tmux confirms the session is gone: it ended it (exit 0), or it was already gone. Any
 * answer used to count, so a kill-session that failed with exit 1 still marked the job stopped.
 */
internal fun tmuxKillConfirmed(result: CaptureResult): Boolean = when (result) {
    is CaptureResult.Success -> result.exitCode == 0 || isSessionNotFound(result.stderr)
    is CaptureResult.OtherError -> isSessionNotFound(result.message)
    else -> false
}

/**
 * A finished poll as a capture. An exit tmux did not report stays null (unknown): it used to be
 * reported as 0, so a command whose outcome nobody saw counted as verified.
 */
internal fun pollCapture(done: PollResult.Done): CaptureResult.Success =
    CaptureResult.Success(done.content, reasonTag(done.reason), done.exitCode)

private fun reasonTag(r: PollResult.Reason): String = when (r) {
    PollResult.Reason.MATCHED -> "MATCHED"
    PollResult.Reason.SETTLED -> "SETTLED"
    PollResult.Reason.TIMEOUT -> "TIMEOUT"
    PollResult.Reason.EXITED -> "EXITED"
}

/**
 * Poll the pane until it exits / matches / settles / times out, and return the screen with the
 * reason in stderr and tmux's exit status (when it had one) in `exitCode`.
 *
 * 2026-10-29 P1 - this replaced a settle-only loop. Two things changed and both matter:
 *   - every poll asks for the pane status in the SAME tmux invocation as the capture, so knowing
 *     the truth costs no extra broadcast;
 *   - the caller's first capture (the batched send) already answers an immediate exit, so
 *     the first sample is free.
 */
private suspend fun pollUntilDone(
    context: Context,
    session: String,
    lines: Int,
    waitFor: String?,
    timeoutMs: Long,
    waitForExit: Boolean = false,
    /** The prompt count before the input; null when unknown (a session without the hook). */
    seq0: Long? = null,
): CaptureResult {
    // One call that waits inside Termux, instead of a round trip every 200 ms from here.
    val timeoutS = (timeoutMs / 1000).coerceAtLeast(1)
    val res = runCommandCapture(
        context,
        "$TERMUX_BIN/bash",
        arrayOf("-c", TermuxSessionWait.SCRIPT, "axon-wait") + TermuxSessionWait.args(
            tmux = "$TERMUX_BIN/tmux",
            session = session,
            lines = lines,
            timeoutS = timeoutS,
            mode = if (waitForExit) TermuxSessionWait.Mode.EXIT else TermuxSessionWait.Mode.SETTLE,
            pattern = waitFor,
            seq0 = seq0,
        ).toTypedArray(),
        TERMUX_HOME,
        timeoutMs + WAIT_MARGIN_MS,
    )
    if (res !is CaptureResult.Success) return res
    val outcome = TermuxSessionWait.parse(res.stdout)
        ?: return CaptureResult.OtherError("the wait returned no result")
    if (outcome.reason == "gone") return CaptureResult.OtherError("can't find session: $session")
    return TermuxSessionWait.asCapture(outcome)
}

/** How much longer than the wait itself its RUN_COMMAND may take. */
private const val WAIT_MARGIN_MS = 10_000L

/**
 * Read a line range out of the session log in ONE broadcast. Returns null when the log does not
 * exist (no pipe, or a session from before P3), which the caller treats as "fall back to the pane".
 */
private suspend fun readLogSlice(
    context: Context,
    session: String,
    fromLine: Int,
    maxLines: Int,
): Pair<LogSlice, Boolean?>? {
    // The same call says whether the session is still alive: a log outlives its session, and a
    // read after a reboot used to return the old log as if the session were still running.
    val cmd = TermuxSessionLog.readCommand(session, fromLine, maxLines + 1) + "; " + sessionAliveProbe(session)
    val res = runCommandCapture(context, "$TERMUX_BIN/sh", arrayOf("-c", cmd), TERMUX_HOME, TMUX_OP_TIMEOUT_MS)
    val out = (res as? CaptureResult.Success)?.stdout ?: return null
    val (body, alive) = splitAliveProbe(out)
    return TermuxSessionLog.parseRead(body, fromLine, maxLines)?.let { it to alive }
}

/** Appended to a log read: a newline (the page may end mid-line), then whether tmux still has it. */
internal fun sessionAliveProbe(session: String): String =
    "echo; \"$TERMUX_BIN/tmux\" has-session -t ${TermuxSessionLog.shellWord(session)} 2>/dev/null && echo RKALIVE=1 || echo RKALIVE=0"

/** Pure: split [sessionAliveProbe]'s last line off a log read. */
internal fun splitAliveProbe(stdout: String): Pair<String, Boolean?> {
    val trimmed = stdout.trimEnd('\n')
    val last = trimmed.substringAfterLast('\n')
    if (!last.startsWith("RKALIVE=")) return stdout to null
    return trimmed.substringBeforeLast('\n', "") to (last == "RKALIVE=1")
}

internal fun sessionErrorEnvelope(error: String, recovery: String) = listOf(
    UIMessagePart.Text(buildJsonObject {
        put("error", error); put("recovery", recovery)
    }.toString())
)

private fun preflight(context: Context): List<UIMessagePart>? =
    when (TermuxIntegration.state(context)) {
        TermuxIntegration.State.NOT_INSTALLED -> sessionErrorEnvelope("termux_not_installed", TermuxAdvice.INSTALL)
        TermuxIntegration.State.NO_PERMISSION -> sessionErrorEnvelope("termux_permission_not_granted", TermuxAdvice.NO_PERMISSION)
        TermuxIntegration.State.READY -> null
    }

private suspend fun sessionNotFoundEnvelope(context: Context, session: String): List<UIMessagePart> {
    termuxLineBuffer.invalidate(session)
    val live = (tmux(context, TmuxOps.listArgv()) as? CaptureResult.Success)?.let { parseSessions(it.stdout) } ?: emptyList()
    return sessionErrorEnvelope(
        "session_not_found",
        "Session '$session' is gone (killed or device rebooted). Live sessions: ${live.joinToString { it.name }.ifEmpty { "none" }}. Start a new one with termux_session_start."
    )
}

fun termuxSessionStartTool(
    context: Context,
    invocation: me.rerere.rikkahub.data.ai.tools.ToolInvocationContext =
        me.rerere.rikkahub.data.ai.tools.ToolInvocationContext.EMPTY,
): Tool = Tool(
    name = "termux_session_start",
    description = "Open a persistent, interactive Termux terminal session (tmux-backed, real pty). Use for ssh into a saved host, anything that prompts for a password/sudo, REPLs, or stateful shells. Returns a session_id; drive it with termux_session_send / termux_session_read. Auto-installs tmux on first use.",
    parameters = {
        InputSchema.Obj(properties = buildJsonObject {
            put("name", buildJsonObject { put("type", "string"); put("description", "Optional friendly label for the session.") })
            put("command", buildJsonObject { put("type", "string"); put("description", "Optional initial command line to run, e.g. 'ssh myhost'.") })
            put("cols", buildJsonObject { put("type", "integer"); put("description", "Terminal width (default $DEFAULT_COLS).") })
            put("rows", buildJsonObject { put("type", "integer"); put("description", "Terminal height (default $DEFAULT_ROWS).") })
        })
    },
    execute = { input ->
        // The safety floor comes first: checked after the start, a refused command still left a
        // tmux session and a job record behind.
        input.jsonObject["command"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let { initial ->
            HardlineCommandGuard.checkCommand(initial)?.let { return@Tool sessionErrorEnvelope("blocked_by_safety_floor", it) }
        }
        preflight(context)?.let { return@Tool it }
        ensureTmux(context)?.let { err ->
            val recovery = if (err == "tmux_installing") {
                "tmux is still installing (download in progress). Wait a moment and call termux_session_start again."
            } else {
                "tmux could not be installed. Open Termux, run 'pkg install tmux', and retry."
            }
            return@Tool sessionErrorEnvelope(err, recovery)
        }
        var live = (tmux(context, TmuxOps.listArgv()) as? CaptureResult.Success)?.let { parseSessions(it.stdout) } ?: emptyList()
        // Reap idle sessions before enforcing the cap: nothing else kills forgotten sessions,
        // so without this the MAX_SESSIONS budget fills permanently. session_activity is epoch
        // seconds, so compare against wall-clock seconds (not SystemClock.elapsedRealtime).
        val nowSecs = System.currentTimeMillis() / 1000
        val stale = staleSessionsToReap(live, nowSecs, SESSION_TTL_MS)
        if (stale.isNotEmpty()) {
            // Only drop a stale session from the live count if its kill actually succeeded.
            // A failed kill (tmux error, session wedged) leaves the session occupying a slot,
            // so optimistically subtracting it would let live.size dip below the true count and
            // transiently blow past MAX_SESSIONS. isSessionNotFound also counts as reaped: the
            // session is already gone, which is the outcome we wanted.
            val reaped = stale.filter { s -> tmuxKillConfirmed(tmux(context, TmuxOps.killArgv(s.name))) }
            reaped.forEach { termuxLineBuffer.invalidate(it.name) }
            // A reaped session's job used to stay RUNNING for ever (kept by retention, listed as live).
            reaped.forEach { s ->
                me.rerere.rikkahub.data.ai.exec.ExecJobs.store?.finishByHandle(
                    s.name,
                    me.rerere.rikkahub.data.ai.exec.ExecStatus.STOPPED,
                )
            }
            live = live - reaped.toSet()
        }
        if (live.size >= MAX_SESSIONS) {
            return@Tool sessionErrorEnvelope("too_many_sessions", "Max $MAX_SESSIONS sessions. Kill one with termux_session_kill first. Live: ${live.joinToString { it.name }}")
        }
        val name = TmuxOps.sessionName(input.jsonObject["name"]?.jsonPrimitive?.contentOrNull)
        termuxLineBuffer.invalidate(name)
        val cols = input.jsonObject["cols"]?.jsonPrimitive?.intOrNull ?: DEFAULT_COLS
        val rows = input.jsonObject["rows"]?.jsonPrimitive?.intOrNull ?: DEFAULT_ROWS
        val jobId = "ex_" + UUID.randomUUID().toString().replace("-", "").take(8)
        // The session shell's start-up file with the prompt hook (rewritten each time, so an app
        // update reaches it).
        runCommandCapture(
            context,
            "$TERMUX_BIN/bash",
            arrayOf("-c", TermuxSessionWait.WRITE_RC_SCRIPT, "axon", TermuxSessionWait.RC_SCRIPT),
            TERMUX_HOME,
            TMUX_OP_TIMEOUT_MS,
        )
        val started = tmux(context, TmuxOps.startArgv(name, cols, rows))
        if (started !is CaptureResult.Success) {
            return@Tool sessionErrorEnvelope("session_start_failed", "tmux new-session failed.")
        }
        // 2026-10-29 P3 - begin recording immediately, before the optional initial command, so the
        // log starts at the session's first byte rather than after its first failure.
        tmux(context, TmuxOps.pipePaneArgv(name))
        val initial = input.jsonObject["command"]?.jsonPrimitive?.contentOrNull
        var firstScreen: String? = null
        var exitedEarly = false
        var earlyExitCode: Int? = null
        var seq0: Long? = null
        // 2026-10-29 P4 - and record the session as a job, so it can be found after this turn ends.
        // The log stays on the Termux side; localLogPath is null, which is how exec_job_read knows
        // to point the model at termux_session_read instead of inventing an empty log.
        // An incognito chat leaves no record; every other session names its conversation.
        if (!invocation.isEphemeral) runCatching {
            me.rerere.rikkahub.data.ai.exec.ExecJobs.store?.record(
                me.rerere.rikkahub.data.ai.exec.ExecJob(
                    id = jobId,
                    conversationId = invocation.callerConversationId,
                    surface = me.rerere.rikkahub.data.ai.exec.ExecSurface.TERMUX_SESSION,
                    command = initial.orEmpty().ifBlank { "interactive session" },
                    startedAtMs = System.currentTimeMillis(),
                    status = me.rerere.rikkahub.data.ai.exec.ExecStatus.RUNNING,
                    handle = name,
                    remoteLogPath = TermuxSessionLog.pathFor(name),
                ),
            )
        }.onFailure { android.util.Log.w("AxonTermux", "session job record failed", it) }
        if (invocation.isEphemeral) TermuxSessionOwners.rememberIncognito(name, invocation.callerConversationId)

        if (!initial.isNullOrBlank()) {
            // 2026-10-29 P1 - the initial command rides one invocation (type + Enter + capture)
            // instead of two broadcasts followed by a separate poll.
            val sent = tmux(
                context,
                TmuxOps.sendAndCaptureArgv(name, initial, emptyList(), enter = true, lines = DEFAULT_READ_LINES),
            )
            if (sent is CaptureResult.Success) {
                val (before, rest) = splitSeq0(sent.stdout)
                seq0 = before
                val (screen, st) = splitCaptureAndStatus(rest)
                firstScreen = screen
                if (st.dead) {
                    exitedEarly = true
                    earlyExitCode = st.exitCode
                } else if (before != null && st.seq != null && st.seq != before) {
                    exitedEarly = true
                    earlyExitCode = st.promptExitCode
                }
            }
        }
        // The session is already created at this point, so a failed screen read (Timeout/
        // Denied/OtherError from the poll) must not crash or report start failure —
        // the model would retry the start and hit too_many_sessions.
        val read = if (exitedEarly) {
            CaptureResult.Success(firstScreen.orEmpty(), "EXITED", earlyExitCode)
        } else {
            pollUntilDone(
                context = context,
                session = name,
                lines = DEFAULT_READ_LINES,
                waitFor = null,
                timeoutMs = DEFAULT_TIMEOUT_S * 1000L,
                seq0 = seq0,
            ) as? CaptureResult.Success
        }
        listOf(UIMessagePart.Text(buildJsonObject {
            put("session_id", name)
            put("screen", read?.let { truncateOut(it.stdout) } ?: "")
            if (read == null) put("note", "Session created, but the initial screen read failed. Use termux_session_read to see the screen.")
        // A successful initial screen read proves the session is alive and
        // producing output. Without it we only know a start was requested.
        }.withEffect(me.rerere.rikkahub.data.ai.tools.readbackEffect(read != null, true)).toString()))
    }
)

fun termuxSessionSendTool(
    context: Context,
    invocation: me.rerere.rikkahub.data.ai.tools.ToolInvocationContext =
        me.rerere.rikkahub.data.ai.tools.ToolInvocationContext.EMPTY,
): Tool = Tool(
    name = "termux_session_send",
    description = "Type input into a session and read what comes back. Set enter=false to type without a newline (e.g. answering a prompt). Use keys for control keys (tmux names: 'C-c', 'Enter', 'Up', 'Tab'). Text typed without Enter accumulates until Enter is pressed, and safety checks see the whole accumulated line, not each fragment. Pass wait_for (substring/regex) to return as soon as expected text appears (e.g. 'password:'), or wait_for_exit=true to wait for the command to actually finish and return its exit_code. Returns the screen, running, exited, exit_code, matched_wait_for, timed_out.",
    parameters = {
        InputSchema.Obj(properties = buildJsonObject {
            put("session_id", buildJsonObject { put("type", "string"); put("description", "Session id from termux_session_start.") })
            put("input", buildJsonObject { put("type", "string"); put("description", "Text to type. Optional if keys is given.") })
            put("enter", buildJsonObject { put("type", "boolean"); put("description", "Press Enter after input. Default true.") })
            put("keys", buildJsonObject { put("type", "array"); put("description", "tmux key names to send (e.g. ['C-c']).") ; put("items", buildJsonObject { put("type", "string") }) })
            put("wait_for", buildJsonObject { put("type", "string"); put("description", "Return as soon as this substring/regex appears on screen.") })
            put("wait_for_exit", buildJsonObject { put("type", "boolean"); put("description", "Wait for the command to finish instead of for the screen to stop changing. Returns exit_code when tmux reports one. Use for builds/tests where silence is not completion.") })
            put("timeout_seconds", buildJsonObject { put("type", "integer"); put("description", "Default $DEFAULT_TIMEOUT_S, max $MAX_TIMEOUT_S.") })
        })
    },
    execute = { input ->
        preflight(context)?.let { return@Tool it }
        val session = input.jsonObject["session_id"]?.jsonPrimitive?.contentOrNull
            ?: return@Tool sessionErrorEnvelope("missing_session_id", "Pass session_id from termux_session_start.")
        if (!TermuxSessionOwners.mayUse(session, invocation.callerConversationId)) return@Tool TermuxSessionOwners.notFound(session)
        val text = input.jsonObject["input"]?.jsonPrimitive?.contentOrNull
        val enter = input.jsonObject["enter"]?.jsonPrimitive?.booleanOrNull ?: true
        val keys = input.jsonObject["keys"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList()
        // Named keys only: tmux types an unknown key name as text, and a lone ';' starts another
        // tmux command - either way a command the guard below never reads.
        TmuxKeys.rejection(keys)?.let { return@Tool sessionErrorEnvelope("invalid_key", it) }
        val waitFor = input.jsonObject["wait_for"]?.jsonPrimitive?.contentOrNull
        val timeoutMs = resolveTimeoutMs(input)
        val waitForExit = resolveWaitForExit(input)
        // 2026-10-29 P2 - guard what the shell will actually execute. Checking only this call's
        // fragment let a command be typed in two pieces: "rm -r" and "f /" are each innocent and
        // together are the exact command the floor refuses.
        val candidate = termuxLineBuffer.preview(session, text.orEmpty())
        val guardLine = when (candidate) {
            is TermuxLineBuffer.Candidate.TooLong -> return@Tool sessionErrorEnvelope(
                "line_too_long",
                "The line typed into this session exceeds " +
                    "${TermuxLineBuffer.DEFAULT_MAX_CHARS} characters. Submit it (enter=true) or " +
                    "clear it (keys=[\"C-c\"]) before typing more.",
            )
            is TermuxLineBuffer.Candidate.LineUnknown -> return@Tool sessionErrorEnvelope(
                "line_unknown",
                "Keys sent earlier edited this session's line, so what is typed there is no longer " +
                    "known. Clear it first (keys=[\"C-u\"] or [\"C-c\"]), then type the whole command.",
            )
            is TermuxLineBuffer.Candidate.Ready -> candidate.line
        }
        HardlineCommandGuard.checkCommand(guardLine)?.let {
            return@Tool sessionErrorEnvelope("blocked_by_safety_floor", it)
        }
        // 2026-10-29 P1 - one tmux invocation carries the text, the keys, Enter and the first
        // capture. It used to be four broadcasts, and a session-not-found could surface as a
        // generic read failure from whichever send happened to notice last.
        val batched = tmux(context, TmuxOps.sendAndCaptureArgv(session, text, keys, enter, DEFAULT_READ_LINES))
        if (sessionGone(batched)) {
            return@Tool sessionNotFoundEnvelope(context, session)
        }
        if (batched !is CaptureResult.Success) {
            return@Tool sessionErrorEnvelope("read_failed", "Input may have been sent, but the screen read failed. Use termux_session_read to see the result.")
        }
        // The bytes are in the pty now, so the buffer must match them, in the order tmux sent
        // them: the text, then the keys (which may submit, clear or edit the line), then Enter.
        termuxLineBuffer.commit(session, text.orEmpty(), submit = false)
        termuxLineBuffer.applyKeys(session, keys)
        if (enter) termuxLineBuffer.commit(session, "", submit = true)
        val (seq0, rest) = splitSeq0(batched.stdout)
        val (firstScreen, firstStatus) = splitCaptureAndStatus(rest)
        val promptReturned = enter && seq0 != null && firstStatus.seq != null && firstStatus.seq != seq0
        val read = when {
            // The command we just typed finished before the capture: report it now instead of
            // waiting on a pane that will never change again.
            firstStatus.dead -> CaptureResult.Success(firstScreen, "EXITED", firstStatus.exitCode)
            promptReturned -> CaptureResult.Success(firstScreen, "EXITED", firstStatus.promptExitCode)
            else -> pollUntilDone(
                context = context,
                session = session,
                lines = DEFAULT_READ_LINES,
                waitFor = waitFor,
                timeoutMs = timeoutMs,
                waitForExit = waitForExit,
                seq0 = seq0.takeIf { enter },
            )
        }
        if (sessionGone(read)) {
            return@Tool sessionNotFoundEnvelope(context, session)
        }
        val r = read as? CaptureResult.Success
            ?: return@Tool sessionErrorEnvelope("read_failed", "Input was sent, but the screen read failed. Use termux_session_read to see the result.")
        listOf(UIMessagePart.Text(buildJsonObject {
            put("screen", truncateOut(r.stdout))
            put("matched_wait_for", r.stderr == "MATCHED")
            put("timed_out", r.stderr == "TIMEOUT")
            // 2026-10-29 P1 - the pane's own verdict, so the model stops inferring "done" from a
            // quiet screen. `running` is honest even when we cannot know more than that.
            put("exited", r.stderr == "EXITED")
            put("running", r.stderr != "EXITED")
            if (r.stderr == "EXITED") {
                r.exitCode?.let { put("exit_code", it) }
            }
        // The screen read back after the input is the observation: the session
        // produced output in response. A timed-out read is still observed (timed_out says so).
        // 2026-10-29 P1 - an EXITED read carries a real exit status, so a non-zero one is an
        // observed failure rather than a generic "verified".
        }.withEffect(
            if (r.stderr == "EXITED") {
                me.rerere.rikkahub.data.ai.tools.exitCodeEffect(r.exitCode)
            } else {
                me.rerere.rikkahub.data.ai.tools.ToolEffect.VERIFIED
            },
        ).toString()))
    }
)

fun termuxSessionReadTool(
    context: Context,
    invocation: me.rerere.rikkahub.data.ai.tools.ToolInvocationContext =
        me.rerere.rikkahub.data.ai.tools.ToolInvocationContext.EMPTY,
): Tool = Tool(
    name = "termux_session_read",
    description = "Re-read a session without sending input. By default this reads the session LOG by line range (from_line, max_lines) so output that has scrolled away is still reachable - use it to inspect a long build after the fact. screen=true returns the live viewport instead (last N lines with lines=). Optional wait_for to wait for expected text, or wait_for_exit=true to block until the command finishes and return its exit_code. Returns running, exited, exit_code, foreground_command, and for log reads from_line/to_line/has_more.",
    parameters = {
        InputSchema.Obj(properties = buildJsonObject {
            put("session_id", buildJsonObject { put("type", "string"); put("description", "Session id.") })
            put("wait_for", buildJsonObject { put("type", "string"); put("description", "Optional substring/regex to wait for.") })
            put("wait_for_exit", buildJsonObject { put("type", "boolean"); put("description", "Block until the command finishes (or the timeout). Returns exit_code when tmux reports one.") })
            put("timeout_seconds", buildJsonObject { put("type", "integer"); put("description", "Used with wait_for / wait_for_exit. Default $DEFAULT_TIMEOUT_S.") })
            put("lines", buildJsonObject { put("type", "integer"); put("description", "Screen mode: how many scrollback lines to capture (default $DEFAULT_READ_LINES).") })
            put("screen", buildJsonObject { put("type", "boolean"); put("description", "Read the live viewport instead of the log. Default false (log, by line range).") })
            put("from_line", buildJsonObject { put("type", "integer"); put("description", "Log mode: first line to return (1-based, default 1). 0 or less reads the LAST max_lines lines (where errors usually are).") })
            put("max_lines", buildJsonObject { put("type", "integer"); put("description", "Log mode: how many lines to return (default $DEFAULT_LOG_LINES, max $MAX_LOG_LINES).") })
        })
    },
    execute = { input ->
        preflight(context)?.let { return@Tool it }
        val session = input.jsonObject["session_id"]?.jsonPrimitive?.contentOrNull
            ?: return@Tool sessionErrorEnvelope("missing_session_id", "Pass session_id from termux_session_start.")
        if (!TermuxSessionOwners.mayUse(session, invocation.callerConversationId)) return@Tool TermuxSessionOwners.notFound(session)
        val waitFor = input.jsonObject["wait_for"]?.jsonPrimitive?.contentOrNull
        val waitForExit = resolveWaitForExit(input)
        val lines = input.jsonObject["lines"]?.jsonPrimitive?.intOrNull ?: DEFAULT_READ_LINES
        val screenMode = input.jsonObject["screen"]?.jsonPrimitive?.booleanOrNull ?: false
        val fromLine = input.jsonObject["from_line"]?.jsonPrimitive?.intOrNull ?: 1
        val maxLines = (input.jsonObject["max_lines"]?.jsonPrimitive?.intOrNull ?: DEFAULT_LOG_LINES)
            .coerceIn(1, MAX_LOG_LINES)
        // 2026-10-29 P3 - "what did it print" and "what is it doing" are different questions. The
        // log answers the first over the whole session; the pane answers the second, now. Waiting
        // is inherently about the live state, so it always goes through the pane.
        val wantsLive = screenMode || !waitFor.isNullOrEmpty() || waitForExit
        if (!wantsLive) {
            val logRead = readLogSlice(context, session, fromLine, maxLines)
            if (logRead != null) {
                val (log, alive) = logRead
                if (log.sizeBytes > TermuxSessionLog.MAX_BYTES) {
                    // Lazy cap: the log is only rewritten when someone actually reads a fat one.
                    runCommandCapture(
                        context,
                        "$TERMUX_BIN/sh",
                        arrayOf("-c", TermuxSessionLog.trimCommand(session)),
                        TERMUX_HOME,
                        TMUX_OP_TIMEOUT_MS,
                    )
                }
                return@Tool listOf(UIMessagePart.Text(buildJsonObject {
                    put("success", true)
                    put("source", "log")
                    put("from_line", log.fromLine)
                    put("to_line", log.fromLine + log.lines.size - 1)
                    put("has_more", log.hasMore)
                    log.totalLines?.let { put("total_lines", it) }
                    if (log.lineTruncated) put("line_truncated", true)
                    // The log outlives its session; say which this is.
                    alive?.let { put("session_alive", it) }
                    put("size_bytes", log.sizeBytes)
                    put("screen", TermuxSessionLog.stripAnsi(log.lines.joinToString("\n")))
                }.toString()))
            }
            // No log (older session, or pipe-pane failed): fall through to the pane, which is
            // still correct, just narrower.
        }
        // 2026-10-29 P1 - a plain read now also reports whether the command is still running and
        // what it exited with. "Is it done" was the question the model could only guess at, and a
        // one-call read is the cheapest place to answer it.
        val read = if (waitFor.isNullOrEmpty() && !waitForExit) {
            tmux(context, TmuxOps.captureWithStatusArgv(session, lines))
        } else {
            // A wait for the command now running ends when the prompt next comes back.
            val seqNow = if (waitForExit) {
                (tmux(context, TmuxOps.captureWithStatusArgv(session, lines)) as? CaptureResult.Success)
                    ?.let { splitCaptureAndStatus(it.stdout).second.seq }
            } else {
                null
            }
            pollUntilDone(context, session, lines, waitFor, resolveTimeoutMs(input), waitForExit, seq0 = seqNow)
        }
        if (sessionGone(read)) {
            return@Tool sessionNotFoundEnvelope(context, session)
        }
        val r = read as? CaptureResult.Success
            ?: return@Tool sessionErrorEnvelope("read_failed", "Could not read session.")
        // The immediate-capture path returns the status line inline; strip it before reporting.
        val (screen, status) = if (r.stderr.isEmpty()) {
            splitCaptureAndStatus(r.stdout)
        } else {
            r.stdout to PaneStatus(
                dead = r.stderr == "EXITED",
                exitCode = if (r.stderr == "EXITED") r.exitCode else null,
                command = null,
            )
        }
        listOf(UIMessagePart.Text(buildJsonObject {
            put("success", true)
            put("screen", truncateOut(screen))
            put("exited", status.dead)
            put("running", !status.dead)
            if (status.exitCode != null) put("exit_code", status.exitCode)
            if (!status.command.isNullOrBlank()) put("foreground_command", status.command)
        }.toString()))
    }
)

fun termuxSessionKillTool(
    context: Context,
    invocation: me.rerere.rikkahub.data.ai.tools.ToolInvocationContext =
        me.rerere.rikkahub.data.ai.tools.ToolInvocationContext.EMPTY,
): Tool = Tool(
    name = "termux_session_kill",
    description = "End a Termux session opened by termux_session_start.",
    parameters = {
        InputSchema.Obj(properties = buildJsonObject {
            put("session_id", buildJsonObject { put("type", "string"); put("description", "Session id to kill.") })
        })
    },
    execute = { input ->
        preflight(context)?.let { return@Tool it }
        val session = input.jsonObject["session_id"]?.jsonPrimitive?.contentOrNull
            ?: return@Tool sessionErrorEnvelope("missing_session_id", "Pass session_id.")
        if (!TermuxSessionOwners.mayUse(session, invocation.callerConversationId)) return@Tool TermuxSessionOwners.notFound(session)
        tmux(context, TmuxOps.killArgv(session))
        termuxLineBuffer.invalidate(session)
        runCatching {
            me.rerere.rikkahub.data.ai.exec.ExecJobs.store?.finishByHandle(
                session,
                me.rerere.rikkahub.data.ai.exec.ExecStatus.STOPPED,
            )
        }.onFailure { android.util.Log.w("AxonTermux", "session job finish failed", it) }
        // `killed` below is the session NAME, not a confirmation: the tool
        // sends the kill and never re-lists to see the session gone. DISPATCHED; call
        // termux_session_list to observe the result.
        listOf(UIMessagePart.Text(buildJsonObject { put("killed", session) }.withEffectField(
            me.rerere.rikkahub.data.ai.tools.ToolEffect.DISPATCHED,
        ).toString()))
    }
)

fun termuxSessionListTool(
    context: Context,
    invocation: me.rerere.rikkahub.data.ai.tools.ToolInvocationContext =
        me.rerere.rikkahub.data.ai.tools.ToolInvocationContext.EMPTY,
): Tool = Tool(
    name = "termux_session_list",
    description = "List this chat's live Termux sessions (id, created, last activity).",
    parameters = { InputSchema.Obj(properties = buildJsonObject {}) },
    execute = { _ ->
        preflight(context)?.let { return@Tool it }
        val jobs = me.rerere.rikkahub.data.ai.exec.ExecJobs.store?.list().orEmpty()
        val list = ((tmux(context, TmuxOps.listArgv()) as? CaptureResult.Success)?.let { parseSessions(it.stdout) } ?: emptyList())
            .filter { TermuxSessionOwners.mayUse(it.name, invocation.callerConversationId, jobs) }
        listOf(UIMessagePart.Text(buildJsonObject {
            put("success", true)
            put("sessions", buildJsonArray {
                list.forEach { s ->
                    add(buildJsonObject {
                        put("session_id", s.name); put("created", s.created); put("last_activity", s.lastActivity)
                    })
                }
            })
        }.toString()))
    }
)

/**
 * What the live session viewer drives: look at a session, interrupt it, end it, list them. The
 * same tmux operations the tools use, without the tool envelope - these are the user's own
 * actions from the viewer, not model calls, so they need no approval.
 */
object TermuxSessionControl {
    data class View(val screen: String, val dead: Boolean, val exitCode: Int?, val command: String?)

    /** The live viewport plus scrollback; null when the session is gone or Termux did not answer. */
    suspend fun capture(context: Context, session: String, lines: Int = 300): View? {
        val res = tmux(context, TmuxOps.captureWithStatusArgv(session, lines)) as? CaptureResult.Success ?: return null
        if (isSessionNotFound(res.stderr)) return null
        val (screen, status) = splitCaptureAndStatus(res.stdout)
        return View(TermuxSessionLog.stripAnsi(screen).trimEnd(), status.dead, status.exitCode, status.command)
    }

    /** Ctrl+C: also resets what the line-safety check knows about the half-typed line. */
    suspend fun interrupt(context: Context, session: String): Boolean {
        val ok = tmux(context, TmuxOps.sendKeysArgv(session, listOf("C-c"))) is CaptureResult.Success
        termuxLineBuffer.invalidate(session)
        return ok
    }

    suspend fun kill(context: Context, session: String): Boolean {
        val ok = tmuxKillConfirmed(tmux(context, TmuxOps.killArgv(session)))
        termuxLineBuffer.invalidate(session)
        runCatching {
            me.rerere.rikkahub.data.ai.exec.ExecJobs.store?.finishByHandle(
                session,
                me.rerere.rikkahub.data.ai.exec.ExecStatus.STOPPED,
            )
        }
        return ok
    }

    data class Session(val name: String, val lastActivityEpochSecs: Long)

    /** Agent-opened sessions (rk_ prefix), most recently active first; empty when none or no tmux. */
    suspend fun list(context: Context): List<Session> =
        ((tmux(context, TmuxOps.listArgv()) as? CaptureResult.Success)?.let { parseSessions(it.stdout) } ?: emptyList())
            .sortedByDescending { it.lastActivity }
            .map { Session(it.name, it.lastActivity) }
}
