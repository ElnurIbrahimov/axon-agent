package me.rerere.rikkahub.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import me.rerere.rikkahub.data.db.entity.ScheduledJobRunEntity
import me.rerere.rikkahub.data.repository.ScheduledJobRepository
import me.rerere.rikkahub.data.repository.ScheduledJobRunRepository

/**
 * Phase 9.5 cron stranded-row sweep, extracted so BOTH the boot/upgrade receiver and the
 * app-start path can heal rows left unfinished by a killed process. Boot alone missed a
 * plain force-stop with no reboot: the optimistic `outcome="success", finishedAtMs=null`
 * row stayed visible in cron history until the next boot, while the unified AgentRun ledger
 * already reported `process_lost` - two ledgers, one stale.
 */
object CronRunSweep {

    /** Same 30-minute staleness cutoff the boot sweep has always used. */
    const val STALENESS_MS = 30L * 60_000L

    /**
     * Testable core: flip every stranded row (unfinished and older than the cutoff) to
     * `process_killed_replay` and return the rows flipped. Idempotent - a second call finds
     * nothing because the first pass stamped `finishedAtMs`.
     */
    suspend fun sweep(
        runRepo: ScheduledJobRunRepository,
        nowMs: Long = System.currentTimeMillis(),
        processStartMs: Long? = null,
    ): List<ScheduledJobRunEntity> {
        // 10-BG-03 - a row started before THIS process began can never still be running in
        // it (a reboot/force-stop killed its worker), so it heals immediately instead of
        // waiting out the 30-minute age cutoff. Rows started during this process keep the
        // age tier, which still covers mid-session wedges.
        val cutoffMs = processStartMs
            ?.let { start -> maxOf(start, nowMs - STALENESS_MS) }
            ?: (nowMs - STALENESS_MS)
        // A row this process is still running is never stranded, however old it is.
        val stranded = runRepo.getStranded(cutoffMs = cutoffMs)
            .filterNot { LiveWork.isLive(LiveWork.Kind.CRON_RUN, it.id) }
        for (row in stranded) {
            runRepo.update(row.copy(
                finishedAtMs = nowMs,
                outcome = "process_killed_replay",
                errorMessage = "worker terminated mid-execute",
            ))
        }
        return stranded
    }

    /**
     * Testable orchestration over [sweep]: cancels the promoted-ongoing "running" chip per
     * row and posts at most ONE aggregate notification. Seams are injectable because the
     * :app unit tests are JVM-only (no Android framework classes on the test classpath).
     */
    suspend fun sweepWith(
        runRepo: ScheduledJobRunRepository,
        jobName: suspend (String) -> String?,
        cancelChip: (Int) -> Unit = {},
        notify: (title: String, text: String) -> Unit = { _, _ -> },
        nowMs: Long = System.currentTimeMillis(),
        processStartMs: Long? = null,
    ): Int {
        val stranded = sweep(runRepo, nowMs = nowMs, processStartMs = processStartMs)
        if (stranded.isEmpty()) return 0
        for (row in stranded) cancelChip(row.jobId.hashCode())
        val jobNames = stranded.mapNotNull { jobName(it.jobId) }.distinct()
        val title = if (stranded.size == 1) "Scheduled job interrupted"
                    else "${stranded.size} scheduled jobs interrupted"
        val text = if (jobNames.size <= 3) jobNames.joinToString(", ")
                   else jobNames.take(3).joinToString(", ") + ", and ${jobNames.size - 3} others"
        notify(title, text)
        return stranded.size
    }

    /** Android entry point used by both the boot receiver and AxonApp.onCreate. */
    suspend fun sweepAndNotify(
        context: Context,
        runRepo: ScheduledJobRunRepository,
        repo: ScheduledJobRepository,
        processStartMs: Long? = null,
    ): Int = sweepWith(
        runRepo = runRepo,
        jobName = { id -> repo.getById(id)?.name },
        cancelChip = { id -> NotificationManagerCompat.from(context).cancel(id) },
        notify = { title, text -> postAggregateNotification(context, title, text) },
        processStartMs = processStartMs,
    )

    private fun postAggregateNotification(ctx: Context, title: String, text: String) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CronJobWorker.CHANNEL_ID) == null) {
            nm.createNotificationChannel(NotificationChannel(
                CronJobWorker.CHANNEL_ID, "Scheduled jobs",
                NotificationManager.IMPORTANCE_DEFAULT))
        }
        val builder = NotificationCompat.Builder(ctx, CronJobWorker.CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setAutoCancel(true)
        try {
            // Fixed notification ID so subsequent sweeps replace the prior aggregate
            // notification rather than stacking up.
            val aggregateNotifId = Int.MAX_VALUE - 100
            NotificationManagerCompat.from(ctx).notify(aggregateNotifId, builder.build())
        } catch (_: SecurityException) { /* POST_NOTIFICATIONS not granted — fine */ }
    }
}
