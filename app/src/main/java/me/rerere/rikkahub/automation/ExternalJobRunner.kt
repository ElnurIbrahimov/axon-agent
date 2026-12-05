package me.rerere.rikkahub.automation

import me.rerere.rikkahub.data.repository.ScheduledJobRepository

/**
 * RUN_JOB (Tasker, with the owner's token): fires one existing scheduled job by its id. [fire]
 * starts the job's own run (CronJobScheduler.triggerNow, a manual fire of CronJobWorker), which
 * gives the run the job's valid pins, seals it, and delivers its answer. A free-text RUN_TASK
 * has no job, so it never gets pins. While he has paused automations ([paused]) nothing fires:
 * a manual fire skips that pause, and a Tasker profile is not him pressing Run now.
 */
class ExternalJobRunner(
    private val jobs: ScheduledJobRepository,
    private val paused: suspend () -> Boolean,
    private val fire: suspend (jobId: String) -> Unit,
) {
    /** "accepted", or "rejected:<reason>". */
    suspend fun run(jobId: String?): String {
        val id = jobId?.trim()?.takeIf { it.isNotEmpty() } ?: return "rejected:missing_job_id"
        if (paused()) return "rejected:automations_paused"
        val job = jobs.getById(id) ?: return "rejected:job_not_found"
        if (!job.enabled) return "rejected:job_disabled"
        fire(job.id)
        return "accepted"
    }
}
