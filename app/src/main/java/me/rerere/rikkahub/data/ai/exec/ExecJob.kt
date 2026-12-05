package me.rerere.rikkahub.data.ai.exec

import kotlinx.serialization.Serializable

/**
 * 2026-10-29 P4 - which machine ran (or runs) a piece of work.
 *
 * The app has four execution surfaces and, until now, no shared name for any of them: the model
 * called a tool, got a text blob back, and whatever the work left behind was only findable by
 * remembering the ids. This enum is the axis the user actually thinks in ("something is running in
 * Termux", "the sandbox is busy"), so it leads the job record.
 */
@Serializable
enum class ExecSurface(val wire: String, val label: String) {
    /** `termux_run_command` in its capture mode: one command, exit code, output captured. */
    TERMUX_ONESHOT("termux_oneshot", "Termux"),

    /** `termux_session_*`: a tmux pty that outlives the call that opened it. */
    TERMUX_SESSION("termux_session", "Termux session"),

    /** `workspace_shell` / `workspace_run_background`: the proot sandbox. */
    WORKSPACE("workspace", "Workspace"),

    /** `shizuku_exec`: adb-level privileges, one shot. */
    SHIZUKU("shizuku", "Shizuku"),

    /** `ssh_exec`: another machine entirely. */
    SSH("ssh", "SSH"),
}

/**
 * The lifecycle of a unit of work. [ORPHANED] is the honest state for "the record outlived the
 * process that could have told us more" - an app restart, a reboot, a killed tmux server. It is not
 * a failure: the work may well have finished, we simply cannot prove it any more.
 */
@Serializable
enum class ExecStatus(val wire: String, val terminal: Boolean) {
    RUNNING("running", false),
    DONE("done", true),
    FAILED("failed", true),
    STOPPED("stopped", true),
    ORPHANED("orphaned", true),
}

/**
 * One unit of work, whichever surface ran it.
 *
 * [handle] is how the surface can be stopped later: a pid, a tmux session name, a workspace process
 * id. [remoteLogPath] is set only where the output is written on the other side of a sandbox
 * boundary (Termux); everything else mirrors into [localLogPath] so `exec_job_read` is uniform.
 */
@Serializable
data class ExecJob(
    val id: String,
    val surface: ExecSurface,
    val conversationId: String? = null,
    val command: String,
    val startedAtMs: Long,
    val status: ExecStatus = ExecStatus.RUNNING,
    val exitCode: Int? = null,
    val handle: String? = null,
    val remoteLogPath: String? = null,
    val localLogPath: String? = null,
    val bytes: Long = 0L,
    val finishedAtMs: Long? = null,
    /**
     * One-time secret a detached Termux job's wrapper sends back when it ends (ExecDoneReceiver):
     * only a broadcast carrying it may mark the job finished. Null for every other job.
     */
    val doneToken: String? = null,
) {
    /** One line for a chip or a log line: what was asked, and how it ended. */
    val summary: String
        get() {
            val exit = exitCode?.let { " (exit $it)" } ?: ""
            return "${surface.label}: ${command.take(80)}$exit"
        }

    companion object {
        /** Storage cap for the command text: enough to recognise the work, not a log of its own. */
        const val MAX_COMMAND_CHARS = 400
    }
}

/** 2026-10-29 P4 - the retention rule, pure so it can be reasoned about in one place. */
internal object ExecRetention {
    const val MAX_JOBS = 20
    const val MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000

    /**
     * Records to keep, newest first. A running job is always kept, regardless of age or count:
     * dropping it would lose the only handle to work that is still alive. The cap applied to
     * running jobs too, so a long build started before 20 quick commands lost its record.
     */
    fun keep(jobs: List<ExecJob>, nowMs: Long): List<ExecJob> = jobs
        .sortedByDescending { it.startedAtMs }
        .let { sorted ->
            var kept = 0
            sorted.filter { job ->
                if (job.status == ExecStatus.RUNNING) return@filter true
                val keepIt = nowMs - job.startedAtMs <= MAX_AGE_MS && kept < MAX_JOBS
                if (keepIt) kept++
                keepIt
            }
        }

    /** Records dropped by [keep] - their log files must be deleted with them. */
    fun dropped(jobs: List<ExecJob>, nowMs: Long): List<ExecJob> {
        val keptIds = keep(jobs, nowMs).mapTo(HashSet()) { it.id }
        return jobs.filter { it.id !in keptIds }
    }
}

/**
 * Whether this job may be listed, read or stopped from [callerConversationId]. A job belongs to the
 * conversation that started it. One recorded without a conversation (before jobs carried one) may
 * come from an incognito chat, so it belongs to none.
 */
fun ExecJob.visibleTo(callerConversationId: String?): Boolean =
    conversationId != null && conversationId == callerConversationId
