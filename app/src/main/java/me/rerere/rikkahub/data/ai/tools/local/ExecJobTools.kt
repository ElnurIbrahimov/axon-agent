package me.rerere.rikkahub.data.ai.tools.local

import android.content.Context
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.exec.ExecJob
import me.rerere.rikkahub.data.ai.exec.ExecJobs
import me.rerere.rikkahub.data.ai.exec.visibleTo
import me.rerere.rikkahub.data.ai.exec.ExecStatus
import me.rerere.rikkahub.data.ai.exec.ExecSurface
import me.rerere.rikkahub.data.ai.tools.ToolEffect
import me.rerere.rikkahub.data.ai.tools.withEffectField
import me.rerere.rikkahub.data.ai.tools.withEffect

/**
 * 2026-10-29 P4 - the three tools that make work nameable after the fact.
 *
 * Before these, the only record of a command was the tool card in the conversation that started it:
 * a proot background process was lost with the process, a Termux `background=true` run discarded its
 * output, a timed-out capture orphaned a live process nobody could stop, and an idle tmux session
 * survived until its TTL. The model could start work it could not point at later.
 *
 * `exec_jobs_list` names the work, `exec_job_read` reads its output, `exec_job_stop` stops it. They
 * are deliberately surface-agnostic: one shape over four machines.
 */

/** Small typed readers so the tool bodies stay about behaviour, not JSON plumbing. */
private fun JsonElement?.obj(): JsonObject? = this?.let { runCatching { it.jsonObject }.getOrNull() }

private fun JsonElement?.stringField(name: String): String? = obj()
    ?.get(name)?.let { runCatching { it.jsonPrimitive.contentOrNull }.getOrNull() }
    ?.takeIf { it.isNotBlank() && it != "null" }

private fun JsonElement?.intField(name: String): Int? = obj()
    ?.get(name)?.let { runCatching { it.jsonPrimitive.intOrNull }.getOrNull() }

private fun JsonElement?.boolField(name: String, default: Boolean = false): Boolean = obj()
    ?.get(name)?.let { runCatching { it.jsonPrimitive.booleanOrNull }.getOrNull() } ?: default

private fun envelope(parts: kotlinx.serialization.json.JsonObject): List<UIMessagePart> =
    listOf(UIMessagePart.Text(parts.toString()))

private fun jobJson(job: ExecJob) = buildJsonObject {
    put("id", job.id)
    put("surface", job.surface.wire)
    put("status", job.status.wire)
    put("command", job.command)
    put("started_at_ms", job.startedAtMs)
    if (job.finishedAtMs != null) put("finished_at_ms", job.finishedAtMs)
    if (job.exitCode != null) put("exit_code", job.exitCode)
    if (!job.handle.isNullOrBlank()) put("handle", job.handle)
    if (job.bytes > 0) put("log_bytes", job.bytes)
    if (!job.conversationId.isNullOrBlank()) put("conversation_id", job.conversationId)
}

fun execJobsListTool(
    context: Context,
    invocation: me.rerere.rikkahub.data.ai.tools.ToolInvocationContext =
        me.rerere.rikkahub.data.ai.tools.ToolInvocationContext.EMPTY,
): Tool = Tool(
    name = "exec_jobs_list",
    parallelSafe = true,
    description = "List work started from THIS conversation on any execution surface (Termux commands and sessions) with its status, exit code and log size. Use it when you need to know what is still running, or to get a job id for exec_job_read / exec_job_stop.",
    parameters = {
        InputSchema.Obj(properties = buildJsonObject {
            put("running_only", buildJsonObject { put("type", "boolean"); put("description", "Only jobs still running. Default false.") })
        })
    },
    execute = { input ->
        val store = ExecJobs.store
            ?: return@Tool envelope(buildJsonObject { put("success", true); put("jobs", buildJsonArray { }); put("note", "job tracking is not initialised in this build") })
        val runningOnly = input.boolField("running_only")
        // Settle Termux work whose end was never reported before saying what is running.
        TermuxReconciler.reconcile(context, store)
        // Only this conversation's jobs: commands and their output belong to the chat that ran
        // them (a job recorded without a conversation belongs to none - see visibleTo).
        val jobs = store.list(running = if (runningOnly) true else null)
            .filter { it.visibleTo(invocation.callerConversationId) }
        envelope(buildJsonObject {
            put("success", true)
            put("jobs", buildJsonArray { jobs.forEach { add(jobJson(it)) } })
        })
    }
)

fun execJobReadTool(
    context: Context,
    invocation: me.rerere.rikkahub.data.ai.tools.ToolInvocationContext =
        me.rerere.rikkahub.data.ai.tools.ToolInvocationContext.EMPTY,
): Tool = Tool(
    name = "exec_job_read",
    parallelSafe = true,
    description = "Read the output of a job started on any execution surface, by line range. Survives the turn that started it: a build that finished an hour ago is still readable. Returns source=log with from_line/to_line/has_more/size_bytes.",
    parameters = {
        InputSchema.Obj(properties = buildJsonObject {
            put("job_id", buildJsonObject { put("type", "string"); put("description", "Job id from exec_jobs_list.") })
            put("from_line", buildJsonObject { put("type", "integer"); put("description", "First line (1-based, default 1). For a Termux log, 0 or less reads the LAST max_lines lines.") })
            put("max_lines", buildJsonObject { put("type", "integer"); put("description", "How many lines (default 120, max 1000).") })
            put("stream", buildJsonObject { put("type", "string"); put("description", "For a captured Termux command: stdout (default) or stderr. Both are kept whole.") })
        })
    },
    execute = { input ->
        val store = ExecJobs.store
            ?: return@Tool envelope(buildJsonObject { put("error", "job_tracking_unavailable") })
        val id = input.stringField("job_id")
            ?: return@Tool envelope(buildJsonObject { put("error", "missing_job_id") })
        // Another conversation's job answers exactly like a missing one: its existence is that
        // conversation's business too.
        val job = store.get(id)?.takeIf { it.visibleTo(invocation.callerConversationId) }
            ?: return@Tool envelope(buildJsonObject {
                put("error", "unknown_job")
                put("recovery", "Call exec_jobs_list to see the jobs that exist.")
            })
        // A session transcript holds whatever was typed into it (sudo and ssh password prompts
        // included), which is why termux_session_read asks first; this read must not bypass that.
        if (job.surface == ExecSurface.TERMUX_SESSION) {
            return@Tool envelope(buildJsonObject {
                put("error", "session_transcript")
                put("recovery", "Read a Termux session with termux_session_read(session_id=${job.handle ?: "?"}).")
                put("job", jobJson(job))
            })
        }
        val fromLine = input.intField("from_line") ?: 1
        val maxLines = (input.intField("max_lines") ?: 120).coerceIn(1, 1000)
        // Termux-side logs (a session's pipe-pane file, a detached run's tee) are not readable from
        // this process - a different uid owns them. Read them through Termux in one broadcast.
        if (job.remoteLogPath != null) {
            // A captured run keeps stdout in <run>/out and stderr beside it in <run>/err.
            val path = if (input.stringField("stream") == "stderr" && job.remoteLogPath.endsWith("/out")) {
                job.remoteLogPath.removeSuffix("/out") + "/err"
            } else {
                job.remoteLogPath
            }
            val cmd = TermuxSessionLog.readPathCommand(path, fromLine, maxLines + 1)
            val res = runCommandCapture(context, "$TERMUX_BIN/sh", arrayOf("-c", cmd), TERMUX_HOME, 8_000L)
            val out = (res as? CaptureResult.Success)?.stdout
            val slice = out?.let { TermuxSessionLog.parseRead(it, fromLine, maxLines) }
            if (slice == null) {
                return@Tool envelope(buildJsonObject {
                    put("error", "log_unreadable")
                    put("recovery", if (job.surface == ExecSurface.TERMUX_SESSION) {
                        "This job runs in a Termux session; read it with termux_session_read(session_id=${job.handle ?: "?"})."
                    } else {
                        "Termux did not return the log; the file may not exist yet."
                    })
                    put("job", jobJson(job))
                })
            }
            return@Tool envelope(buildJsonObject {
                put("success", true)
                put("source", "termux_log")
                put("job_id", id)
                put("status", job.status.wire)
                put("from_line", slice.fromLine)
                put("to_line", slice.fromLine + slice.lines.size - 1)
                put("has_more", slice.hasMore)
                slice.totalLines?.let { put("total_lines", it) }
                if (slice.lineTruncated) put("line_truncated", true)
                put("size_bytes", slice.sizeBytes)
                put("screen", TermuxSessionLog.stripAnsi(slice.lines.joinToString("\n")))
            })
        }
        val page = store.readLog(id, fromLine, maxLines)
            ?: return@Tool envelope(buildJsonObject {
                put("error", "no_log")
                put("note", "The job has no captured output (it may still be running, or the surface writes nothing until it exits).")
                put("job", jobJson(job))
            })
        envelope(buildJsonObject {
            put("success", true)
            put("source", "log")
            put("job_id", id)
            put("status", job.status.wire)
            put("from_line", page.fromLine)
            put("to_line", page.fromLine + page.lines.size - 1)
            put("has_more", page.hasMore)
            put("size_bytes", page.sizeBytes)
            put("screen", TermuxSessionLog.stripAnsi(page.lines.joinToString("\n")))
        })
    }
)

fun execJobStopTool(
    context: Context,
    invocation: me.rerere.rikkahub.data.ai.tools.ToolInvocationContext =
        me.rerere.rikkahub.data.ai.tools.ToolInvocationContext.EMPTY,
): Tool = Tool(
    name = "exec_job_stop",
    description = "Stop work this agent started: kills a Termux session, terminates a background command's process, or stops a workspace background process. Returns whether the stop was confirmed. A job that already finished returns already_finished, not an error.",
    parameters = {
        InputSchema.Obj(properties = buildJsonObject {
            put("job_id", buildJsonObject { put("type", "string"); put("description", "Job id from exec_jobs_list.") })
        })
    },
    execute = { input ->
        val store = ExecJobs.store
            ?: return@Tool envelope(buildJsonObject { put("error", "job_tracking_unavailable") })
        val id = input.stringField("job_id")
            ?: return@Tool envelope(buildJsonObject { put("error", "missing_job_id") })
        val job = store.get(id)?.takeIf { it.visibleTo(invocation.callerConversationId) }
            ?: return@Tool envelope(buildJsonObject { put("error", "unknown_job") })
        if (job.status.terminal) {
            return@Tool envelope(buildJsonObject {
                put("success", true)
                put("already_finished", true)
                put("status", job.status.wire)
                if (job.exitCode != null) put("exit_code", job.exitCode)
            })
        }
        val outcome = stopJob(context, job, store)
        // A stop is confirmed only when the kill command itself succeeded. The effect field says
        // exactly that; anything else would repeat the "didn't throw means it happened" mistake the
        // effect contract exists to prevent.
        val body = buildJsonObject {
            put("success", outcome.confirmed)
            put("job_id", id)
            put("surface", job.surface.wire)
            put("status", if (outcome.confirmed) ExecStatus.STOPPED.wire else job.status.wire)
            if (!outcome.reason.isNullOrBlank()) put("note", outcome.reason)
        }
        listOf(UIMessagePart.Text(
            body.withEffect(if (outcome.confirmed) ToolEffect.VERIFIED else ToolEffect.DISPATCHED)
                .toString(),
        ))
    }
)

internal data class StopOutcome(val confirmed: Boolean, val reason: String? = null)

/**
 * Stop a job on its own surface. Confirmed means the surface accepted the kill (tmux reported
 * success, or the process was signalled); it does not mean the process is provably reaped - that
 * would need a follow-up read, which the caller can do with exec_jobs_list.
 */
internal suspend fun stopJob(context: Context, job: ExecJob, store: me.rerere.rikkahub.data.ai.exec.ExecJobStore): StopOutcome {
    val handle = job.handle
    return when (job.surface) {
        ExecSurface.TERMUX_SESSION -> {
            if (handle.isNullOrBlank()) return StopOutcome(false, "no session handle recorded")
            val res = runCommandCapture(
                context,
                "$TERMUX_BIN/tmux",
                arrayOf("kill-session", "-t", handle),
                TERMUX_HOME,
                8_000L,
            )
            val ok = tmuxKillConfirmed(res)
            if (ok) store.finish(job.id, ExecStatus.STOPPED)
            termuxLineBuffer.invalidate(handle)
            StopOutcome(ok, if (ok) null else "tmux kill-session failed: ${(res as? CaptureResult.OtherError)?.message}")
        }
        ExecSurface.TERMUX_ONESHOT -> {
            // A run folder names the whole process group: end every process the command started,
            // not only the shell that launched it.
            TermuxRuns.runIdOf(handle)?.let { runId ->
                val res = runCommandCapture(
                    context,
                    "$TERMUX_BIN/bash",
                    arrayOf("-c", TermuxRuns.killScript(runId)),
                    TERMUX_HOME,
                    8_000L,
                    killOnTimeout = false,
                )
                val out = (res as? CaptureResult.Success)?.stdout.orEmpty()
                return when {
                    out.contains("rk_killed") -> {
                        store.finish(job.id, ExecStatus.STOPPED)
                        StopOutcome(true)
                    }
                    // No live group under the run folder: the work ended on its own (a timed-out
                    // capture that later finished). Its exit status was never seen.
                    out.contains("rk_gone") || out.contains("rk_unknown") -> {
                        store.finish(job.id, ExecStatus.ORPHANED)
                        StopOutcome(true, "it had already ended; its exit status was not recorded")
                    }
                    else -> StopOutcome(false, "the stop command did not run")
                }
            }
            val pid = handle?.takeIf { it.all(Char::isDigit) && it.isNotEmpty() }
                ?: return StopOutcome(false, "this command did not report a pid, so it cannot be signalled")
            val res = runCommandCapture(
                context,
                "$TERMUX_BIN/sh",
                arrayOf("-c", "kill -TERM $pid 2>/dev/null || kill -KILL $pid"),
                TERMUX_HOME,
                8_000L,
            )
            val ok = res is CaptureResult.Success && res.exitCode == 0
            if (ok) store.finish(job.id, ExecStatus.STOPPED)
            StopOutcome(ok, if (ok) null else "kill failed for pid $pid")
        }
        ExecSurface.WORKSPACE, ExecSurface.SHIZUKU, ExecSurface.SSH ->
            // The other surfaces land in P4c-e; until then the record is honest about it rather
            // than claiming a stop that never happened.
            StopOutcome(false, "stopping this surface is not implemented yet (P4c-e)")
    }
}
