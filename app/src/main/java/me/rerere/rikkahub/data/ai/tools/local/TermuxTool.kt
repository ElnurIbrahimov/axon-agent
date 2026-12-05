package me.rerere.rikkahub.data.ai.tools.local

import me.rerere.rikkahub.data.ai.tools.withEffectField
import me.rerere.rikkahub.data.ai.tools.withEffect
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.add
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
import me.rerere.rikkahub.data.ai.AgentTurnTracker
import me.rerere.rikkahub.data.preferences.TermuxDefaults
import me.rerere.rikkahub.data.preferences.TermuxRuntime
import java.util.UUID

/**
 * Where the rest of a cut capture lives: the job record keeps the whole output, and the next
 * unread line is the one after the last line shown. Pure.
 */
internal fun fullOutputPointer(jobId: String, shown: String): String =
    "exec_job_read(job_id=\"$jobId\", from_line=${shown.count { it == '\n' } + 1})"

/**
 * 2026-10-29 P4 - a detached run used to send its output to /dev/null and hand back a pid nothing
 * could use: no log, no list, no kill. The wrapper now tees to a Termux-side log that the job record
 * points at, so `exec_job_read` can read it and `exec_job_stop` can signal the pid.
 */
internal fun detachedLogPathFor(jobId: String): String = "${TermuxSessionLog.DIR}/$jobId.log"

/**
 * A detached run: its own process group under the job's run folder (so a stop ends the whole
 * thing), output to [logPath], and [onDone] fired after the child exits, whatever the command
 * does. See [TermuxRuns.detachedScript].
 */
internal fun wrapDetachedToLog(command: String, logPath: String, onDone: String? = null, runId: String): String =
    TermuxRuns.detachedScript(runId, command, logPath, onDone)

/**
 * C1 fix round 2: how a termux_run_command his "Allow <host> for this task" covered runs, or null
 * when [hostGrant] is not set or this call is not a grammar read of that very host. It runs with
 * none of the chat's prelude (carried exports, ~/.axon/ctx env, carried folder) under `env -i` with
 * a fixed minimal environment, its line rewritten by HostGrantGrammar.cleanCommandLine (curl `-q`
 * first: no curlrc; wget `--no-config --max-redirect=0`).
 */
internal fun hostGrantInvocation(input: kotlinx.serialization.json.JsonElement, hostGrant: String?): Pair<String, Array<String>>? {
    if (hostGrant == null) return null
    val json = input.toString()
    if (me.rerere.rikkahub.data.ai.tools.HostGrantGrammar.host("termux_run_command", json) != hostGrant) return null
    val line = me.rerere.rikkahub.data.ai.tools.HostGrantGrammar.cleanCommandLine("termux_run_command", json) ?: return null
    val prefix = "/data/data/com.termux/files/usr"
    return "$TERMUX_BIN_DIR/env" to arrayOf(
        "-i",
        // Wave 3: a folder of its own for each run (unguessable, never made), not his home: jq,
        // curl and wget read no ~/.jq, ~/.netrc or ~/.curlrc of his and write no ~/.wget-hsts.
        "HOME=$prefix/tmp/axon-grant-${java.util.UUID.randomUUID()}",
        "PREFIX=$prefix",
        "PATH=$prefix/bin",
        "TMPDIR=$prefix/tmp",
        "LANG=en_US.UTF-8",
        "$TERMUX_BIN_DIR/bash",
        "--noprofile",
        "--norc",
        "-c",
        line,
    )
}

private const val TERMUX_PACKAGE = "com.termux"
private const val TERMUX_RUN_COMMAND_SERVICE = "com.termux.app.RunCommandService"
private const val TERMUX_RUN_COMMAND_ACTION = "com.termux.RUN_COMMAND"
private const val TERMUX_BIN_DIR = "/data/data/com.termux/files/usr/bin"
@android.annotation.SuppressLint("SdCardPath")
private const val TERMUX_HOME_DIR = "/data/data/com.termux/files/home"

// Termux delivers stdout / stderr / exitCode via a result Bundle attached to the
// RUN_COMMAND_PENDING_INTENT we register. Documented at:
// https://github.com/termux/termux-app/wiki/RUN_COMMAND-Intent
private const val EXTRA_PENDING_INTENT = "com.termux.RUN_COMMAND_PENDING_INTENT"
private const val EXTRA_RESULT_BUNDLE = "result"
private const val RESULT_KEY_STDOUT = "stdout"
private const val RESULT_KEY_STDERR = "stderr"
private const val RESULT_KEY_EXIT_CODE = "exitCode"
private const val RESULT_KEY_ERR = "err"
private const val RESULT_KEY_ERRMSG = "errmsg"
// Sent as Strings, and only when Termux cut the stream (it keeps the END).
private const val RESULT_KEY_STDOUT_ORIGINAL_LENGTH = "stdout_original_length"
private const val RESULT_KEY_STDERR_ORIGINAL_LENGTH = "stderr_original_length"
private const val KILL_TIMEOUT_MS = 6_000L

/** How many characters Termux dropped from the start of a stream, from its original length. Pure. */
internal fun droppedChars(originalLength: String?, received: String): Int =
    originalLength?.trim()?.toIntOrNull()?.let { (it - received.length).coerceAtLeast(0) } ?: 0

/**
 * End [runId]'s whole process group (see [TermuxRuns.killScript]). Runs even while its caller is
 * being cancelled, which is exactly when Stop needs it, and never throws.
 */
internal suspend fun killTermuxRun(ctx: Context, runId: String) {
    try {
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            runCommandCapture(
                ctx,
                "$TERMUX_BIN_DIR/bash",
                arrayOf("-c", TermuxRuns.killScript(runId)),
                TERMUX_HOME_DIR,
                KILL_TIMEOUT_MS,
                killOnTimeout = false,
            )
        }
    } catch (e: Exception) {
        android.util.Log.w("AxonTermux", "kill of run $runId failed", e)
    }
}

// DEFAULT_CAPTURE_TIMEOUT_MS, MAX_RETURNED_STDOUT, MAX_RETURNED_STDERR removed — read from
// TermuxRuntime at call time so they reflect any user edits from Settings → Termux.

/**
 * Termux installation + integration probe used by both the LLM tool and the toggle row in
 * the assistant tools page.
 */
internal object TermuxIntegration {
    enum class State { NOT_INSTALLED, NO_PERMISSION, READY }

    /**
     * Process-scoped timestamp of the last successful end-to-end smoke test. The toggle row
     * in the assistant Local-tools page reads this so the green indicator persists across
     * navigations within the session. It also survives app restarts: [TermuxPreferences]
     * restores it from DataStore via [restoreVerifiedAt] at startup and re-persists every
     * change through [persister] (see GitHub issue #14 — users had to reconnect on every
     * launch because this was in-memory only).
     */
    @Volatile
    var lastVerifiedOkAtMs: Long = 0L
        private set

    /**
     * Write-path for [lastVerifiedOkAtMs] set by [me.rerere.rikkahub.data.preferences.TermuxPreferences]
     * at startup, so every [markVerifiedOk] / [clearVerified] persists to DataStore without
     * this object needing an Android [android.content.Context] of its own.
     */
    @Volatile
    var persister: ((Long) -> Unit)? = null

    fun markVerifiedOk() {
        lastVerifiedOkAtMs = System.currentTimeMillis()
        persister?.invoke(lastVerifiedOkAtMs)
    }

    fun clearVerified() {
        lastVerifiedOkAtMs = 0L
        persister?.invoke(lastVerifiedOkAtMs)
    }

    /**
     * Restore a timestamp persisted in a previous process, called once from
     * [me.rerere.rikkahub.data.preferences.TermuxPreferences]'s init block before any user
     * interaction. Does not invoke [persister] — the value already came from disk, so there
     * is nothing new to write back.
     */
    fun restoreVerifiedAt(ms: Long) {
        lastVerifiedOkAtMs = ms
    }

    fun state(ctx: Context): State {
        val pm = ctx.packageManager
        val installed = try {
            pm.getPackageInfo(TERMUX_PACKAGE, 0); true
        } catch (_: Throwable) { false }
        if (!installed) return State.NOT_INSTALLED
        val granted = androidx.core.content.ContextCompat.checkSelfPermission(
            ctx, "com.termux.permission.RUN_COMMAND"
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!granted) return State.NO_PERMISSION
        return State.READY
    }

    /**
     * Run a tiny `echo` smoke test through the Termux RUN_COMMAND service and wait for the
     * result bundle. Returns true iff the bundle came back with our marker on stdout, which
     * proves the entire chain works (manifest perm + runtime perm + allow-external-apps in
     * termux.properties + Termux is allowed to start a background session).
     */
    /**
     * What the app's Termux features rely on beyond the basic run: tmux for terminal sessions,
     * `am` for the background-job finish signal, base64 for the file tools. Returns the missing
     * command names (empty when all are there); null when Termux did not answer.
     */
    suspend fun missingExtras(ctx: Context, timeoutMs: Long = TermuxRuntime.verifyTimeoutMs): List<String>? {
        val res = runCommandCapture(
            ctx,
            "$TERMUX_BIN_DIR/bash",
            arrayOf("-c", "for c in ${EXTRA_COMMANDS.joinToString(" ")}; do command -v \"\$c\" >/dev/null || echo \"missing=\$c\"; done"),
            TERMUX_HOME_DIR,
            timeoutMs,
        ) as? CaptureResult.Success ?: return null
        return parseMissingExtras(res.stdout)
    }

    val EXTRA_COMMANDS: List<String> get() = TermuxDoctor.NEEDED.keys.toList()

    /** Pure: `missing=<name>` lines to names. */
    fun parseMissingExtras(stdout: String): List<String> =
        stdout.lineSequence().map { it.trim() }.filter { it.startsWith("missing=") }.map { it.removePrefix("missing=") }.toList()

    suspend fun verify(ctx: Context, timeoutMs: Long = TermuxRuntime.verifyTimeoutMs): VerifyResult {
        val s = state(ctx)
        if (s == State.NOT_INSTALLED) return VerifyResult.NotInstalled
        if (s == State.NO_PERMISSION) return VerifyResult.NoPermission
        val result = runCommandCapture(
            ctx = ctx,
            executable = "$TERMUX_BIN_DIR/bash",
            arguments = arrayOf("-c", "echo RIKKAHUB_OK"),
            workingDir = TERMUX_HOME_DIR,
            timeoutMs = timeoutMs,
            // The setup check proves RUN_COMMAND itself: the bridge is started through it.
            viaBridge = false,
        )
        return verifyResultOf(result)
    }

    /**
     * What the smoke test's result means. A timeout used to be reported as allow-external-apps
     * missing, but Termux answers that case with an explicit error; silence means Termux did not
     * run at all (asleep, battery-restricted, never opened).
     */
    fun verifyResultOf(result: CaptureResult): VerifyResult = when (result) {
        is CaptureResult.Success -> if (result.stdout.contains("RIKKAHUB_OK"))
            VerifyResult.Ok else VerifyResult.UnexpectedOutput(result.stdout)
        is CaptureResult.Timeout -> VerifyResult.NoAnswer
        is CaptureResult.ExternalAppsOff -> VerifyResult.AllowExternalAppsMissing
        is CaptureResult.Denied -> VerifyResult.NoPermission
        is CaptureResult.OtherError -> VerifyResult.OtherError(result.message)
    }

    sealed class VerifyResult {
        data object NotInstalled : VerifyResult()
        data object NoPermission : VerifyResult()
        data object AllowExternalAppsMissing : VerifyResult()
        /** Termux never answered: asleep, battery-restricted, or never opened since install. */
        data object NoAnswer : VerifyResult()
        data object Ok : VerifyResult()
        data class UnexpectedOutput(val stdout: String) : VerifyResult()
        data class OtherError(val message: String) : VerifyResult()
    }
}

/**
 * 2026-10-29 P4 - the one place a one-shot Termux run becomes a job record.
 *
 * The record is written RUNNING before the command is dispatched, with its run folder as the
 * handle: a quick detached job's finish broadcast used to arrive before its record existed and
 * was dropped, leaving it RUNNING forever, and a run cut short by Stop left no record at all.
 * [finishTermuxJob] then settles it.
 */
private suspend fun recordTermuxStart(
    jobId: String,
    command: String,
    runId: String,
    detachedLogPath: String?,
    invocation: me.rerere.rikkahub.data.ai.tools.ToolInvocationContext,
    doneToken: String? = null,
) {
    // An incognito chat leaves no record of what it ran; every other job names its conversation,
    // which is who may list, read or stop it.
    if (invocation.isEphemeral) return
    val store = me.rerere.rikkahub.data.ai.exec.ExecJobs.store ?: return
    try {
        store.record(
            me.rerere.rikkahub.data.ai.exec.ExecJob(
                id = jobId,
                conversationId = invocation.callerConversationId,
                surface = me.rerere.rikkahub.data.ai.exec.ExecSurface.TERMUX_ONESHOT,
                command = command,
                startedAtMs = System.currentTimeMillis(),
                status = me.rerere.rikkahub.data.ai.exec.ExecStatus.RUNNING,
                handle = TermuxRuns.handleFor(runId),
                remoteLogPath = detachedLogPath,
                doneToken = doneToken,
            ),
        )
    } catch (e: Exception) {
        android.util.Log.w("AxonTermux", "job record failed for $jobId", e)
    }
}

/**
 * Settle the record [recordTermuxStart] wrote. A captured run is DONE/FAILED with its output
 * mirrored into the local log; a detached run stays RUNNING until its finish broadcast; a timeout
 * stays RUNNING too - the command may still be at work, and its run folder still stops it.
 */
private suspend fun finishTermuxJob(
    jobId: String,
    result: CaptureResult,
    background: Boolean,
    invocation: me.rerere.rikkahub.data.ai.tools.ToolInvocationContext,
) {
    if (invocation.isEphemeral) return
    val store = me.rerere.rikkahub.data.ai.exec.ExecJobs.store ?: return
    try {
        when {
            background && result is CaptureResult.Success -> Unit
            result is CaptureResult.Success -> {
                val text = buildString {
                    append(result.stdout)
                    if (result.stderr.isNotBlank()) append("\n").append(result.stderr)
                }
                store.appendLog(jobId, text)
                store.get(jobId)?.let { job ->
                    store.record(
                        job.copy(
                            localLogPath = store.logFile(jobId).absolutePath,
                            bytes = store.logFile(jobId).length(),
                        ),
                    )
                }
                store.finish(
                    jobId,
                    if (result.exitCode == 0) me.rerere.rikkahub.data.ai.exec.ExecStatus.DONE
                    else me.rerere.rikkahub.data.ai.exec.ExecStatus.FAILED,
                    result.exitCode,
                )
            }
            result is CaptureResult.Timeout -> Unit
            // The run may still be going: its end (or the reconciler) settles the record.
            result is CaptureResult.OtherError && result.message.startsWith("bridge_lost") -> Unit
            else -> store.finish(jobId, me.rerere.rikkahub.data.ai.exec.ExecStatus.FAILED)
        }
    } catch (e: Exception) {
        android.util.Log.w("AxonTermux", "job finish failed for $jobId", e)
    }
}

internal sealed class CaptureResult {
    data class Success(
        val stdout: String,
        val stderr: String,
        /** Null when the exit status is unknown (a tmux pane that died without reporting one). */
        val exitCode: Int?,
        /**
         * Characters Termux dropped from the START of each stream: it keeps only the last 100K
         * (50K each when both have text). 0 when nothing was dropped.
         */
        val stdoutDropped: Int = 0,
        val stderrDropped: Int = 0,
        /**
         * For a run whose whole output was kept in Termux ([TermuxRuns.keptWrapperScript]): the
         * full sizes. [stdout]/[stderr] then hold only their start and end.
         */
        val fullStdoutBytes: Long? = null,
        val fullStderrBytes: Long? = null,
    ) : CaptureResult()
    data object Timeout : CaptureResult()
    data object Denied : CaptureResult()
    /** Termux refused: `allow-external-apps` is not set in ~/.termux/termux.properties. */
    data object ExternalAppsOff : CaptureResult()
    data class OtherError(val message: String) : CaptureResult()
}

/**
 * Wrap [executable]/[arguments] so the real command runs through `bash -c` and prints a
 * per-call [marker] right after it exits, whatever its exit status. `bash -c <script> <name>
 * <args...>` binds `$0` to `<name>` and `$@` to the rest, so the original executable goes in
 * the `$0` slot with no `--` separator (a `--` there would land the executable in `$1` and run
 * the wrong thing). Arguments stay literal argv entries, never interpolated into the script
 * text, so bytes like spaces, `$(...)` and `;` survive unchanged. Pure.
 */
internal fun buildMarkerWrappedArgv(
    bashPath: String,
    executable: String,
    arguments: Array<String>,
    marker: String,
    runId: String = TermuxRuns.newRunId(),
    /** Keep the whole output in Termux and return its start and end within these byte budgets. */
    keep: Pair<Int, Int>? = null,
    onDetachedEnd: String? = null,
): Pair<String, Array<String>> {
    val script = if (keep != null) {
        TermuxRuns.keptWrapperScript(runId, marker, keep.first, keep.second, onDetachedEnd = onDetachedEnd)
    } else {
        TermuxRuns.wrapperScript(runId, marker)
    }
    return bashPath to (arrayOf("-c", script, executable, *arguments))
}

/**
 * Decide whether a Termux result bundle is the real completion, as opposed to the early
 * start-ACK broadcast Termux fires immediately (`err=-1, exitCode=0`, empty stdout/stderr -
 * byte-identical to a successful empty run). An actual internal error ([err] != -1) or a
 * nonzero [exitCode] is always terminal - a denial or a real failure never reaches the marker
 * print. Otherwise (err=-1, exitCode=0, the ack shape) it is terminal only once [stdout] carries
 * our per-call [marker], which only the real completion broadcast can print. Termux's
 * StreamGobbler appends a `"\n"` after every line it reassembles, including the marker line, so
 * the marker is never the literal last character - trim trailing whitespace before comparing.
 * Pure.
 */
internal fun isTerminalResult(err: Int, exitCode: Int, stdout: String, marker: String): Boolean {
    if (err != -1 || exitCode != 0) return true
    return stdout.trimEnd().endsWith(marker)
}

/**
 * Remove the trailing `"\n" + marker` appended by [buildMarkerWrappedArgv]'s script, restoring
 * the command's real stdout. Leaves [stdout] untouched when the marker isn't present (e.g. an
 * error bundle whose script never reached the `printf`). Termux's StreamGobbler appends a
 * trailing `"\n"` after the marker line that the script itself never printed, so trim it before
 * matching the suffix - everything before `"\n" + marker` is the command's real stdout, trailing
 * whitespace included. Pure.
 */
internal fun stripTerminationMarker(stdout: String, marker: String): String {
    val trimmed = stdout.trimEnd()
    val suffix = "\n$marker"
    return if (trimmed.endsWith(suffix)) trimmed.removeSuffix(suffix) else stdout
}

/**
 * Dispatch a Termux command and suspend until it completes (or times out), returning the
 * captured output. Implementation registers a one-shot BroadcastReceiver, hands a
 * PendingIntent for it to Termux, and waits on a CompletableDeferred until Termux fires
 * the broadcast back. Always uses background mode internally because the result-bundle
 * delivery path only fires for background commands.
 */
internal suspend fun runCommandCapture(
    ctx: Context,
    executable: String,
    arguments: Array<String>,
    workingDir: String,
    // Default reads from the runtime holder so callers that don't pass a timeout get the
    // user-configured value, not a stale compile-time constant.
    timeoutMs: Long = TermuxRuntime.commandTimeoutMs,
    /** The run folder the command's process group is recorded under (see [TermuxRuns]). */
    runId: String = TermuxRuns.newRunId(),
    /**
     * Whether a timeout ends the command. Internal calls are killed; a user's command is kept
     * running as a job it can be stopped from, and `pkg install` is never cut mid-dpkg.
     */
    killOnTimeout: Boolean = true,
    /** Keep the whole output in `~/.axon/runs/<runId>` and return its start and end (stdout, stderr budgets). */
    keep: Pair<Int, Int>? = null,
    /** Through axon-bridge when the Fast bridge setting is on and the helper is up. */
    viaBridge: Boolean = true,
    /**
     * For a kept run left running at its timeout: what to run (with `$ec`) when it ends, so the
     * owner hears about it (the job's finish signal).
     */
    onDetachedEnd: String? = null,
    /** Output so far while it runs (bridge only: RUN_COMMAND answers at the end). */
    onOutput: ((String) -> Unit)? = null,
): CaptureResult {
    // Mark Termux as freshly touched BEFORE we issue the broadcast. The notification
    // listener uses this signal to suppress Termux's foreground-service notification
    // updates (the "0 sessions, N tasks" pill) from auto-forwarding to Telegram while
    // the agent is actively running shell commands. Without this, every internal
    // runCommandCapture (whisper_status, transcribe_audio_file, etc.) makes Termux
    // flap its notification and the listener forwards each flap to the user's chat.
    // The touch here covers ALL callers of runCommandCapture, so individual tool
    // factories don't have to remember to call it themselves.
    me.rerere.rikkahub.data.ai.AgentTurnTracker.touchPackage(TERMUX_PACKAGE, "com.termux.api")
    if (viaBridge && TermuxRuntime.fastBridge) {
        TermuxBridge.capture(
            ctx, executable, arguments, workingDir, timeoutMs, runId, killOnTimeout, keep,
            onDetachedEnd = onDetachedEnd, onOutput = onOutput,
        )?.let { return it }
    }
    val resultDeferred = CompletableDeferred<Bundle>()
    val resultAction = "${ctx.packageName}.TERMUX_RESULT_${UUID.randomUUID()}"
    // Per-call completion marker (see buildMarkerWrappedArgv / isTerminalResult). Termux's
    // start-ACK broadcast is byte-identical to a successful empty run (err=-1, exitCode=0,
    // empty output), so without this the tool used to return early on the ACK and report
    // success while the command was still running (#83).
    val marker = UUID.randomUUID().toString()
    val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            // Termux's RunCommandService fires the PendingIntent *twice* in 0.118.x:
            // - once almost immediately as a "started" / acknowledgement broadcast with
            //   intent.extras == null
            // - again when the command actually completes, this time with a "result" Bundle
            //   containing stdout / stderr / exitCode.
            // FLAG_ONE_SHOT used to consume the first empty fire and the real one was
            // never delivered. Now we ignore empty broadcasts and only complete the
            // deferred when we see a usable payload.
            val keys = intent.extras?.keySet()?.joinToString(",")
            val bundle = intent.getBundleExtra(EXTRA_RESULT_BUNDLE)
            android.util.Log.i(
                "AxonTermux",
                "broadcast: action=${intent.action} hasExtras=${intent.extras != null} extraKeys=[$keys] hasResultBundle=${bundle != null}",
            )
            if (bundle == null && intent.extras == null) return  // empty ack, wait for real fire
            if (bundle != null) {
                // Do NOT log stdout/stderr content: command output can carry secrets and
                // lands in logcat in release builds. Log only non-sensitive metadata.
                android.util.Log.i(
                    "AxonTermux",
                    "result bundle keys=${bundle.keySet().joinToString(",")} exit=${bundle.getInt(RESULT_KEY_EXIT_CODE, -999)} err=${bundle.getInt(RESULT_KEY_ERR, -999)} errmsg='${bundle.getString(RESULT_KEY_ERRMSG, "<null>")}'",
                )
            }
            // Some Termux variants put the keys directly on the broadcast intent rather than
            // nested under "result". Support both shapes by falling back to flat extras.
            val effective = bundle ?: intent.extras ?: Bundle()
            // A populated but non-terminal bundle is the start-ACK: ignore it and keep waiting
            // for the marker-bearing completion broadcast; the overall timeout still bounds it.
            if (!isTerminalResult(
                    err = effective.getInt(RESULT_KEY_ERR, -1),
                    exitCode = effective.getInt(RESULT_KEY_EXIT_CODE, -1),
                    stdout = effective.getString(RESULT_KEY_STDOUT).orEmpty(),
                    marker = marker,
                )
            ) return
            if (resultDeferred.isActive) resultDeferred.complete(effective)
        }
    }
    val filter = IntentFilter(resultAction)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        ctx.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
    } else {
        @Suppress("UnspecifiedRegisterReceiverFlag")
        ctx.registerReceiver(receiver, filter)
    }

    val pi = try {
        val resultIntent = Intent(resultAction).setPackage(ctx.packageName)
        PendingIntent.getBroadcast(
            ctx,
            resultAction.hashCode(),
            resultIntent,
            // Termux fires this PendingIntent twice (started ack + final result). Using
            // FLAG_ONE_SHOT used to consume the ack and lose the real result; FLAG_MUTABLE
            // lets Termux append its own extras to the intent it sends.
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
        )
    } catch (t: Throwable) {
        try { ctx.unregisterReceiver(receiver) } catch (_: Throwable) {}
        return CaptureResult.OtherError("PendingIntent creation failed: ${t.message}")
    }

    // Always dispatch through bash so the marker print above is reachable, regardless of what
    // executable the caller asked for. Known behaviour change, accepted: the raw
    // executable/arguments tool path (termuxRunCommandTool) used to bypass bash and now
    // requires it - verify() already hard-requires $TERMUX_BIN_DIR/bash and TermuxSessionTool
    // already assumes bash, so this does not add a new class of dependency.
    val (wrappedExecutable, wrappedArguments) = buildMarkerWrappedArgv(
        bashPath = "$TERMUX_BIN_DIR/bash",
        executable = executable,
        arguments = arguments,
        marker = marker,
        runId = runId,
        keep = keep,
        onDetachedEnd = onDetachedEnd,
    )
    val intent = Intent().apply {
        setClassName(TERMUX_PACKAGE, TERMUX_RUN_COMMAND_SERVICE)
        action = TERMUX_RUN_COMMAND_ACTION
        putExtra("com.termux.RUN_COMMAND_PATH", wrappedExecutable)
        putExtra("com.termux.RUN_COMMAND_ARGUMENTS", wrappedArguments)
        putExtra("com.termux.RUN_COMMAND_WORKDIR", workingDir)
        putExtra("com.termux.RUN_COMMAND_BACKGROUND", true)
        putExtra(EXTRA_PENDING_INTENT, pi)
    }

    return try {
        startTermuxService(ctx, intent)
        val bundle = withTimeoutOrNull(timeoutMs) { resultDeferred.await() }
        if (bundle == null) {
            if (killOnTimeout) {
                killTermuxRun(ctx, runId)
            } else if (keep != null && onDetachedEnd != null) {
                // Left running: its wrapper sends the finish signal if it finds this mark.
                startTermuxBackground(ctx, "$TERMUX_BIN_DIR/touch", stdin = null, args = arrayOf(TermuxRuns.dirFor(runId) + "/detached"))
            }
            CaptureResult.Timeout
        } else {
            // Per the Termux RUN_COMMAND wiki: `err = -1` (= Activity.RESULT_OK) means
            // "no internal error" — i.e. the success sentinel. Any value other than -1
            // is an actual Termux internal failure (service start failed, manual exit,
            // OS killed it, etc). Earlier revisions inverted this and rejected the
            // success path because err=-1 != 0.
            val errCode = bundle.getInt(RESULT_KEY_ERR, -1)
            if (errCode != -1) {
                classifyTermuxError(errCode, bundle.getString(RESULT_KEY_ERRMSG).orEmpty())
            } else {
                val rawOut = bundle.getString(RESULT_KEY_STDOUT).orEmpty()
                val rawErr = bundle.getString(RESULT_KEY_STDERR).orEmpty()
                val kept = keep?.let { TermuxRuns.parseKept(stripTerminationMarker(rawOut, marker), runId) }
                if (kept != null) {
                    return CaptureResult.Success(
                        stdout = kept.stdout,
                        stderr = kept.stderr,
                        exitCode = kept.exitCode ?: bundle.getInt(RESULT_KEY_EXIT_CODE, -1),
                        fullStdoutBytes = kept.stdoutBytes,
                        fullStderrBytes = kept.stderrBytes,
                    )
                }
                CaptureResult.Success(
                    stdout = stripTerminationMarker(rawOut, marker),
                    stderr = rawErr,
                    exitCode = bundle.getInt(RESULT_KEY_EXIT_CODE, -1),
                    stdoutDropped = droppedChars(bundle.getString(RESULT_KEY_STDOUT_ORIGINAL_LENGTH), rawOut),
                    stderrDropped = droppedChars(bundle.getString(RESULT_KEY_STDERR_ORIGINAL_LENGTH), rawErr),
                )
            }
        }
    } catch (t: SecurityException) {
        CaptureResult.Denied
    } catch (c: kotlinx.coroutines.CancellationException) {
        // A Stop must stop the command too, not only the caller: Termux kept running it unseen.
        killTermuxRun(ctx, runId)
        throw c
    } catch (t: Throwable) {
        CaptureResult.OtherError(t.message ?: t::class.java.simpleName)
    } finally {
        try { ctx.unregisterReceiver(receiver) } catch (_: Throwable) {}
        try { pi.cancel() } catch (_: Throwable) {}
    }
}

/**
 * LLM-callable termux command tool. Defaults to capture mode (background command, output
 * returned in the JSON envelope so the model can reason about it). Pass `interactive=true`
 * for the legacy "open visible Termux session" mode where the user sees output live but
 * the bot cannot read it.
 */
fun termuxRunCommandTool(
    context: Context,
    invocation: me.rerere.rikkahub.data.ai.tools.ToolInvocationContext =
        me.rerere.rikkahub.data.ai.tools.ToolInvocationContext.EMPTY,
): Tool = Tool(
    name = "termux_run_command",
    description = """
        Execute a shell command in Termux - the phone's real Linux environment: the user's own
        installed packages, ~/ files and checkouts, and anything that must persist or touch the
        device. (The workspace_* tools are a separate sandbox for scratch projects; prefer Termux
        whenever the task is about the user's own setup.) Within a chat cd and export carry over
        to the next call, like one terminal (working_dir, when given, wins); background runs and
        incognito chats start fresh.
        stdin is closed, so anything that asks a question gets end-of-input and fails fast: pass
        -y to pkg/apt (pkg install -y x) and use non-interactive flags; for prompts, passwords,
        REPLs or ssh use termux_session_start instead. stdout / stderr / exit_code come back; long
        output shows its start and its end. A command still running at timeout_seconds keeps
        running as a job (job_id) you can read or stop with exec_job_read / exec_job_stop.
        apt/apt-get are wrapped with DEBIAN_FRONTEND=noninteractive and keep existing config files.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("command", buildJsonObject {
                    put("type", "string")
                    put("description", "Shell command line, e.g. 'pkg update && pkg upgrade -y'. Mutually exclusive with executable+arguments.")
                })
                put("executable", buildJsonObject {
                    put("type", "string")
                    put("description", "Absolute path to executable, e.g. /data/data/com.termux/files/usr/bin/bash. Pairs with arguments[].")
                })
                put("arguments", buildJsonObject {
                    put("type", "array")
                    put("description", "Argument list when using executable mode")
                    put("items", buildJsonObject { put("type", "string") })
                })
                put("working_dir", buildJsonObject {
                    put("type", "string")
                    put("description", "Working directory. Defaults to Termux home (/data/data/com.termux/files/home).")
                })
                put("background", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Command mode only. If true, launch the command fully detached (nohup, streams redirected) and return immediately with its PID. Use for servers / long-running processes that would otherwise keep the capture pipe open and block until timeout. When it ends, the user gets a notification with a Continue button that tells you in this chat. Default false.")
                })
                put("timeout_seconds", buildJsonObject {
                    put("type", "integer")
                    put("description", "Capture-mode timeout in seconds. Omit or pass 0 to use the user-configured default (Settings -> Termux). Max ${TermuxDefaults.MAX_COMMAND_TIMEOUT_SECONDS} s.")
                })
            }
        )
    },
    execute = { input ->
        val rawCommand = input.jsonObject["command"]?.jsonPrimitive?.contentOrNull
        val executable = input.jsonObject["executable"]?.jsonPrimitive?.contentOrNull
        val argumentsArr = input.jsonObject["arguments"]?.jsonArray
        val workingDir = (input.jsonObject["working_dir"]?.jsonPrimitive?.contentOrNull ?: TermuxRuntime.defaultWorkingDir)
            .let { if (it.isBlank()) it else TermuxFiles.resolve(it) }
        val background = input.jsonObject["background"]?.jsonPrimitive?.contentOrNull
            ?.toBooleanStrictOrNull() ?: false
        // Read the user-configured default command timeout at call time. The LLM can override
        // per-call with timeout_seconds (0 = use runtime default, otherwise capped at
        // MAX_COMMAND_TIMEOUT_SECONDS = 600 s, raised from the old 300 s ceiling).
        val configuredTimeoutMs = TermuxRuntime.commandTimeoutMs
        val rawTimeout = input.jsonObject["timeout_seconds"]?.jsonPrimitive?.intOrNull
        val timeoutMs = when {
            rawTimeout == null || rawTimeout == 0 -> configuredTimeoutMs
            else -> rawTimeout.coerceIn(1, TermuxDefaults.MAX_COMMAND_TIMEOUT_SECONDS).toLong() * 1000
        }

        if (rawCommand.isNullOrBlank() && executable.isNullOrBlank()) {
            return@Tool listOf(
                UIMessagePart.Text(
                    buildJsonObject { put("error", "either 'command' or 'executable' is required") }.toString()
                )
            )
        }
        if (background && rawCommand.isNullOrBlank()) {
            return@Tool listOf(
                UIMessagePart.Text(
                    buildJsonObject { put("error", "background needs 'command' (a shell line), not 'executable'") }.toString()
                )
            )
        }
        if (!rawCommand.isNullOrBlank() && !executable.isNullOrBlank()) {
            return@Tool listOf(
                UIMessagePart.Text(
                    buildJsonObject { put("error", "command and executable are mutually exclusive") }.toString()
                )
            )
        }

        // Pre-flight: Termux installed?
        when (TermuxIntegration.state(context)) {
            TermuxIntegration.State.NOT_INSTALLED -> {
                return@Tool listOf(
                    UIMessagePart.Text(
                        buildJsonObject {
                            put("error", "termux_not_installed")
                            put("recovery", TermuxAdvice.INSTALL)
                        }.toString()
                    )
                )
            }
            TermuxIntegration.State.NO_PERMISSION -> {
                return@Tool listOf(
                    UIMessagePart.Text(
                        buildJsonObject {
                            put("error", "termux_permission_not_granted")
                            put("recovery", TermuxAdvice.NO_PERMISSION)
                        }.toString()
                    )
                )
            }
            TermuxIntegration.State.READY -> Unit  // proceed
        }

        // Mark Termux + Termux:API as freshly touched by the agent so the notification
        // listener stops forwarding their persistent foreground notifications ("0 sessions",
        // "1 session", "2 sessions") to the user's Telegram chat for the duration of the
        // turn plus a short grace window. The user knows the agent is running Termux work;
        // they don't need a Telegram ping for every session counter flap.
        AgentTurnTracker.touchPackage(TERMUX_PACKAGE, "com.termux.api")

        // Prepend a noninteractive preamble for `command` mode so apt/pkg upgrades don't
        // hang waiting for "keep your existing config?" debconf prompts. Only applies to
        // the bash -c path; raw executable+arguments callers get no wrapping.
        // Gated on TermuxRuntime.aptWrapEnabled — user can disable from Settings → Termux.
        // 2026-10-29 P4 - one id for the whole run: it names the detached log file below AND the
        // job record at the end, so a background command can be read and stopped later.
        val jobId = "ex_" + UUID.randomUUID().toString().replace("-", "").take(8)
        // Background runs signal their end; so does a foreground run still going at its timeout.
        val doneToken = if (!invocation.isEphemeral) {
            me.rerere.rikkahub.service.ExecDoneSignal.newToken()
        } else {
            null
        }
        // Fix round 2: a call his host grant covered runs clean (no prelude, no rc files, no redirects).
        val coveredRun = hostGrantInvocation(input, kotlinx.coroutines.currentCoroutineContext()[me.rerere.rikkahub.data.ai.tools.ToolCallScope]?.hostGrant)
        val (resolvedExe, resolvedArgs) = if (coveredRun != null) {
            coveredRun
        } else if (rawCommand != null) {
            // apt/dpkg noninteractive wrapping, gated on TermuxRuntime.aptWrapEnabled (user can
            // disable from Settings -> Termux).
            val preamble = if (TermuxRuntime.aptWrapEnabled) {
                "export DEBIAN_FRONTEND=noninteractive NEEDRESTART_MODE=a; " +
                    "apt(){ command apt -o Dpkg::Options::='--force-confdef' -o Dpkg::Options::='--force-confold' \"\$@\"; }; " +
                    "apt-get(){ command apt-get -o Dpkg::Options::='--force-confdef' -o Dpkg::Options::='--force-confold' \"\$@\"; }; " +
                    "export -f apt apt-get; "
            } else ""
            // background: detach so a long-running child doesn't keep the capture pipe open and
            // stall the result bundle until timeout. Same inherited-fd hazard as the SSH exec
            // channel; wrapDetachedCommand applies the identical nohup + redirect + echo-pid fix.
            // A detached job reports its end to the app (notification + Continue), but only when
            // there is a record to finish: incognito runs keep none.
            val body = if (background) {
                val signal = doneToken?.let {
                    me.rerere.rikkahub.service.ExecDoneSignal.broadcastLine(context.packageName, jobId, it)
                }
                wrapDetachedToLog(rawCommand, detachedLogPathFor(jobId), onDone = signal, runId = jobId)
            } else {
                rawCommand
            }
            // A chat's folder and exports carry over between its calls (not background ones,
            // which run long and would undo later calls, and not incognito, which keeps nothing).
            val chatShell = invocation.callerConversationId
                ?.takeIf { !background && !invocation.isEphemeral }
                ?.let { TermuxChatShell.prelude(it, restoreCwd = input.jsonObject["working_dir"] == null) }
                .orEmpty()
            "$TERMUX_BIN_DIR/bash" to arrayOf("-c", preamble + chatShell + body)
        } else {
            val args = argumentsArr?.mapNotNull { it.jsonPrimitive.contentOrNull }
                ?.toTypedArray()
                ?: emptyArray()
            executable!! to args
        }

        // Capture mode (default).
        // 2026-10-29 P4 - every run leaves a record, whichever way it ends. It is written before
        // the dispatch, so a Stop mid-run and a fast finish broadcast both find it.
        recordTermuxStart(
            jobId = jobId,
            command = rawCommand ?: (executable + " " + resolvedArgs.joinToString(" ")),
            runId = jobId,
            detachedLogPath = when {
                background -> detachedLogPathFor(jobId)
                !invocation.isEphemeral -> TermuxRuns.outPath(jobId)
                else -> null
            },
            invocation = invocation,
            doneToken = doneToken,
        )
        val startedAt = System.currentTimeMillis()
        val tracked = !invocation.isEphemeral && me.rerere.rikkahub.data.ai.exec.ExecJobs.store != null
        // An rm of plain paths is archived first (up to 4 MB) for the Undo button.
        val undoId = if (tracked && !background && rawCommand != null &&
            me.rerere.rikkahub.data.ai.tools.ShellRisk.Flag.DELETE in me.rerere.rikkahub.data.ai.tools.ShellRisk.commandFlags(rawCommand)
        ) {
            TermuxUndo.recordRm(context, scriptRunner(context), TermuxUndo.rmTargets(rawCommand))
        } else {
            null
        }
        // The card shows a foreground command's output while it runs (fast bridge only).
        val liveKey = if (background || invocation.isEphemeral) null
        else kotlinx.coroutines.currentCoroutineContext()[me.rerere.rikkahub.data.ai.tools.ToolCallScope]?.toolCallId
        var liveSoFar: String? = null
        val capture = try {
            if (background) {
                // The dispatch only starts the detached job; its own run folder is the job id.
                runCommandCapture(context, resolvedExe, resolvedArgs, workingDir, timeoutMs)
            } else {
                // A command still at work when the capture gives up keeps running as this job; one
                // with no record (incognito) could never be stopped, so it ends at the timeout.
                runCommandCapture(
                    context, resolvedExe, resolvedArgs, workingDir, timeoutMs,
                    runId = jobId,
                    killOnTimeout = !tracked,
                    // A tracked run keeps its whole output in Termux for exec_job_read; incognito keeps none.
                    keep = if (tracked) TermuxRuntime.maxStdoutBytes to TermuxRuntime.maxStderrBytes else null,
                    onDetachedEnd = if (tracked) doneToken?.let {
                        me.rerere.rikkahub.service.ExecDoneSignal.broadcastLine(context.packageName, jobId, it)
                    } else null,
                    onOutput = liveKey?.let { key -> { text: String -> TermuxLive.update(key, text) } },
                )
            }
        } catch (c: kotlinx.coroutines.CancellationException) {
            // Stop: the command is ended (runCommandCapture killed its group); so is its record,
            // which otherwise stayed RUNNING for good.
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                if (background) killTermuxRun(context, jobId)
                if (tracked) me.rerere.rikkahub.data.ai.exec.ExecJobs.store?.finish(jobId, me.rerere.rikkahub.data.ai.exec.ExecStatus.STOPPED)
            }
            throw c
        } finally {
            liveSoFar = liveKey?.let { TermuxLive.take(it) }
        }
        val durationMs = System.currentTimeMillis() - startedAt
        finishTermuxJob(jobId, capture, background, invocation)
        val payload = termuxRunPayload(capture, jobId, tracked, background, timeoutMs, durationMs, outputSoFar = liveSoFar)
            .let { p -> if (undoId != null) kotlinx.serialization.json.JsonObject(p + ("undo_id" to kotlinx.serialization.json.JsonPrimitive(undoId))) else p }
        listOf(UIMessagePart.Text(payload.toString()))
    }
)

/**
 * The model's view of one termux_run_command result. Long output keeps its start and its end
 * (errors are usually last); what Termux itself dropped is named; each failure says its real
 * cause and fix. Pure apart from the default budgets.
 */
internal fun termuxRunPayload(
    capture: CaptureResult,
    jobId: String,
    tracked: Boolean,
    background: Boolean,
    timeoutMs: Long,
    durationMs: Long,
    maxOut: Int = TermuxRuntime.maxStdoutBytes,
    maxErr: Int = TermuxRuntime.maxStderrBytes,
    /** What a foreground run printed before its timeout (fast bridge), for the model. */
    outputSoFar: String? = null,
): kotlinx.serialization.json.JsonObject = when (capture) {
    is CaptureResult.Success -> buildJsonObject {
        put("success", true)
        put("mode", if (background) "background" else "capture")
        put("exit_code", capture.exitCode)
        put("duration_ms", durationMs)
        // A kept run arrives already cut by Termux to its start and end; cutting again would
        // only lose more. Its full sizes say whether anything was left out.
        val out = keptOrCut(capture.stdout, capture.fullStdoutBytes, maxOut)
        val err = keptOrCut(capture.stderr, capture.fullStderrBytes, maxErr)
        put("stdout", out.text)
        if (capture.stderr.isNotBlank()) put("stderr", err.text)
        capture.fullStdoutBytes?.let { put("stdout_bytes", it) }
        if (background && tracked) put("job_id", jobId)
        // The whole output is kept with the job record; say where the omitted part starts.
        if ((out.cut || err.cut) && tracked) {
            put("job_id", jobId)
            put(
                "full_output",
                if (out.cut) fullOutputPointer(jobId, out.head)
                else "exec_job_read(job_id=\"$jobId\", stream=\"stderr\")",
            )
        }
        val dropped = capture.stdoutDropped + capture.stderrDropped
        if (dropped > 0) {
            put("termux_dropped_chars", dropped)
            put("termux_note", "Termux keeps only the last 100K characters of output; the first $dropped were lost before Axon saw them. Re-run with output sent to a file (cmd > ~/out.txt 2>&1) and read it with termux_read_file.")
        }
        if (capture.exitCode != 0) put("note", "Non-zero exit code; check stderr (its end is shown).")
    // Termux handed us a real exit status for a captured run, so the
    // outcome is OBSERVED: zero verifies, non-zero is an observed failure.
    }.withEffect(me.rerere.rikkahub.data.ai.tools.exitCodeEffect(capture.exitCode))
    is CaptureResult.Timeout -> buildJsonObject {
        put("error", "timeout")
        if (tracked && !background) {
            put("job_id", jobId)
            put("running", true)
            outputSoFar?.takeIf { it.isNotBlank() }?.let { put("output_so_far", it) }
            put(
                "note",
                "Still running after ${timeoutMs / 1000}s; it carries on in the background as job $jobId. " +
                    "Its whole output is kept: read it with exec_job_read(job_id=\"$jobId\"); end it with exec_job_stop. " +
                    "When it ends the owner gets a notification whose Continue tells you here.",
            )
        } else {
            // Honesty: the capture gave up, but the command it launched may still be running.
            put("note", "The capture timed out; the command may still be running.")
        }
        put("recovery", "If even a quick command times out, Termux is not answering: ${TermuxAdvice.NO_ANSWER}")
    }
    is CaptureResult.ExternalAppsOff -> buildJsonObject {
        put("error", "termux_external_apps_off")
        put("recovery", TermuxAdvice.EXTERNAL_APPS_OFF)
    }
    is CaptureResult.Denied -> buildJsonObject {
        put("error", "termux_permission_denied")
        put("recovery", TermuxAdvice.NO_PERMISSION)
    }
    is CaptureResult.OtherError -> buildJsonObject {
        if (isBackgroundStartBlocked(capture.message)) {
            put("error", "termux_background_start_blocked")
            put("recovery", TermuxAdvice.BACKGROUND_BLOCKED)
        } else {
            put("error", "termux_run_failed")
        }
        put("reason", capture.message)
    }
}

/** A kept run's text as Termux cut it, or a capture cut here, with what the pointer needs. */
private fun keptOrCut(text: String, fullBytes: Long?, maxBytes: Int): ModelCut {
    if (fullBytes == null) return cutForModel(text, maxBytes)
    val cut = fullBytes > maxBytes
    val head = if (cut) text.substringBefore("\n\u2026[") else text
    return ModelCut(text, cut = cut, omittedBytes = if (cut) (fullBytes - maxBytes).toInt().coerceAtLeast(0) else 0, head = head)
}

/**
 * Start [path] as a Termux background task with [stdin] and no result: how axon-bridge is
 * launched, so its token never appears in argv or on disk.
 */
internal fun startTermuxBackground(ctx: Context, path: String, stdin: String?, args: Array<String> = emptyArray()) {
    me.rerere.rikkahub.data.ai.AgentTurnTracker.touchPackage(TERMUX_PACKAGE, "com.termux.api")
    val intent = Intent().apply {
        setClassName(TERMUX_PACKAGE, TERMUX_RUN_COMMAND_SERVICE)
        action = TERMUX_RUN_COMMAND_ACTION
        putExtra("com.termux.RUN_COMMAND_PATH", path)
        if (args.isNotEmpty()) putExtra("com.termux.RUN_COMMAND_ARGUMENTS", args)
        putExtra("com.termux.RUN_COMMAND_WORKDIR", TERMUX_HOME_DIR)
        putExtra("com.termux.RUN_COMMAND_BACKGROUND", true)
        if (stdin != null) putExtra("com.termux.RUN_COMMAND_STDIN", stdin)
    }
    startTermuxService(ctx, intent)
}

/**
 * Starts Termux's RunCommandService as a foreground service, as the Termux RUN_COMMAND wiki
 * asks on Android 8+: the service calls startForeground itself. A plain startService was
 * refused whenever Termux was not already running ("Not allowed to start service ... app is
 * in background"), which failed the Diagnose check and every command after Termux was idle.
 */
internal fun startTermuxService(ctx: Context, intent: Intent) {
    ctx.startForegroundService(intent)
}
