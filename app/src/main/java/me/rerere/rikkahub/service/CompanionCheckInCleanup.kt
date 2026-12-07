package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity

/**
 * 2026-10-29 - the daily companion check-in was removed from the app on request.
 *
 * Removing a feature is not enough when the feature is a CRON JOB: the row lives in the database
 * and keeps waking the worker with its old prompt. The Scheduled jobs page can still delete it by
 * hand, but its own toggle is gone, so he would have to notice it first. Restoring a backup made
 * before the removal swaps in the whole database and brings the row back.
 *
 * So the id set is still identifiable and gets deleted on every boot (one query when nothing
 * matches). Kept pure and separate from [me.rerere.rikkahub.AxonApp] so the matching rule can be
 * tested: the app class is Android plumbing, the rule is the thing that can be wrong.
 */
internal object CompanionCheckInCleanup {

    /** The stable id prefix the removed feature used. */
    const val JOB_ID_PREFIX = "companion-checkin-"

    /** The name the removed feature gave its job. */
    const val JOB_NAME = "Companion check-in"

    /**
     * Rows built by older versions carried a `companion` tag instead of the stable id, so both
     * shapes have to be recognized - a tag-matched row would otherwise outlive the cleanup. The tag
     * alone is not enough: a job he tags `companion` himself is his, so it also needs the old name.
     */
    fun staleJobIds(jobs: List<ScheduledJobEntity>): List<String> = jobs
        .filter { job ->
            job.id.startsWith(JOB_ID_PREFIX) ||
                (job.name == JOB_NAME && job.tags?.split(',')?.any { it.trim() == "companion" } == true)
        }
        .map { it.id }
}
