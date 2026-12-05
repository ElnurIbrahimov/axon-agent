package me.rerere.rikkahub.service

import com.cronutils.model.time.ExecutionTime
import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity
import java.time.Instant
import java.time.ZoneId

/**
 * Pure function. Given a job's catchup policy and the last-run / now timestamps,
 * compute (a) how many WorkManager enqueues to issue, at what stagger, and for which
 * missed-window slots, and (b) how many run-history rows to write with
 * outcome='skipped_catchup' for the windows we deliberately drop.
 *
 * Lives outside CronBootReceiver so it can be unit-tested without WorkManager.
 */
object CatchupPlanner {

    private const val FIRE_ALL_CAP = 20
    private const val FIRE_ALL_STAGGER_MS = 2_000L

    /**
     * A once-fire more than this stale is history, not a task: firing
     * "send the morning report" weeks late is worse than recording it missed (one
     * skipped row), and the user's intent has clearly moved on.
     */
    internal const val STALE_ONCE_CATCHUP_MS = 24L * 60 * 60 * 1000

    /**
     * Upper bound on 'skipped_catchup' rows written per job per boot. collectMatchesBetween's
     * own loop cap (10_000) is a last-resort safety net, not a real bound: a job that was
     * off for months with a frequent schedule can still reach it, and CronBootReceiver
     * inserts one Room row per skipped window sequentially. Capping here keeps that
     * insert burst small regardless of how long the device was off.
     */
    private const val SKIPPED_ROWS_CAP = 100

    data class CatchupPlan(
        /** Delays to pass to OneTimeWorkRequestBuilder.setInitialDelay. */
        val fireDelaysMs: List<Long>,
        /** Number of windows we deliberately did NOT fire (record as 'skipped_catchup'). */
        val skippedCatchupCount: Int,
        /**
         * The missed-window timestamp for each fire in
         * [fireDelaysMs], so every catchup run row carries its OWN scheduledAtMs. Sharing one
         * stamp made fires #2..N collide with the replay/concurrency guards and get dropped.
         * Empty = legacy stamping (the receiver falls back to `job.nextRunAtMs ?: nowMs`).
         */
        val fireSlotsMs: List<Long> = emptyList(),
    )

    /**
     * [lastSkippedSlotMs] is the newest slot a deliberate skip left (ScheduledJobRunDao
     * .latestSkippedSlotMs). A window skipped for quiet hours or a pause, and the skipped_catchup
     * rows of an earlier boot, write a row without moving lastRunAtMs, so without it a reboot
     * caught those windows up again. A cancelled or killed run and a manual run do not count.
     */
    fun plan(job: ScheduledJobEntity, lastRunMs: Long?, nowMs: Long, lastSkippedSlotMs: Long? = null): CatchupPlan {
        return when (job.scheduleType) {
            "once" -> planOnce(job, nowMs)
            "cron" -> planCron(job, listOfNotNull(lastRunMs, lastSkippedSlotMs).maxOrNull(), nowMs)
            else   -> CatchupPlan(emptyList(), 0)
        }
    }

    /**
     * once-mode catchup: if the target time has passed and the job has never fired,
     * enqueue it immediately (delay 0). No skipped rows — the fire actually happens,
     * just late. If it already fired (lastRunAtMs != null), nothing to do.
     */
    private fun planOnce(job: ScheduledJobEntity, nowMs: Long): CatchupPlan {
        val at = job.atUnixMs ?: return CatchupPlan(emptyList(), 0)
        val alreadyFired = job.lastRunAtMs != null
        if (alreadyFired) return CatchupPlan(emptyList(), 0)
        return when {
            at >= nowMs -> // Fire is still in the future; normal scheduler.schedule() will handle it.
                CatchupPlan(emptyList(), 0)

            // A once-fire older than a day is recorded missed, not fired
            // late: a weeks-stale "good morning" is noise, and one skipped row explains it.
            nowMs - at > STALE_ONCE_CATCHUP_MS ->
                CatchupPlan(emptyList(), 1)

            else -> // Missed once-fire within the window: enqueue immediately (slightly late).
                CatchupPlan(listOf(0L), 0)
        }
    }

    private fun planCron(job: ScheduledJobEntity, lastRunMs: Long?, nowMs: Long): CatchupPlan {
        val expr = job.cronExpression ?: return CatchupPlan(emptyList(), 0)
        val cron = CronExpressionParser.parse(expr).getOrNull() ?: return CatchupPlan(emptyList(), 0)
        val zone = job.timezone?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: ZoneId.systemDefault()
        val et = ExecutionTime.forCron(cron)

        // The job's own window, as the scheduler arms it: nothing before startAtUnixMs (inclusive)
        // and nothing after endAtUnixMs.
        val from = maxOf(lastRunMs ?: job.createdAtMs, (job.startAtUnixMs ?: (Long.MIN_VALUE / 2)) - 1)
        val until = minOf(nowMs, job.endAtUnixMs ?: Long.MAX_VALUE)
        val missed = collectMatchesBetween(et, zone, fromMsExclusive = from, toMsInclusive = until)

        return when (job.catchup) {
            "skip"      -> CatchupPlan(emptyList(), missed.size.coerceAtMost(SKIPPED_ROWS_CAP))
            "fire_once" -> if (missed.isEmpty()) CatchupPlan(emptyList(), 0)
                           else CatchupPlan(listOf(0L), (missed.size - 1).coerceAtMost(SKIPPED_ROWS_CAP))
            "fire_all"  -> {
                // Keep the most recent windows: when more windows were missed than the cap,
                // the freshest ones are the ones worth replaying; the rest are recorded
                // skipped. Each fired window keeps its own slot timestamp.
                val slots = missed.takeLast(FIRE_ALL_CAP)
                val delays = slots.indices.map { it * FIRE_ALL_STAGGER_MS }
                val skipped = (missed.size - slots.size).coerceAtLeast(0).coerceAtMost(SKIPPED_ROWS_CAP)
                CatchupPlan(delays, skipped, fireSlotsMs = slots)
            }
            else -> CatchupPlan(emptyList(), 0)
        }
    }

    /** Walk forward from [fromMsExclusive] in cron-utils, collecting matches up to [toMsInclusive]. */
    private fun collectMatchesBetween(
        et: ExecutionTime,
        zone: ZoneId,
        fromMsExclusive: Long,
        toMsInclusive: Long,
    ): List<Long> {
        if (toMsInclusive <= fromMsExclusive) return emptyList()
        val matches = ArrayList<Long>()
        var cursor = Instant.ofEpochMilli(fromMsExclusive).atZone(zone)
        while (true) {
            val next = et.nextExecution(cursor).orElse(null) ?: break
            val nextMs = next.toInstant().toEpochMilli()
            if (nextMs > toMsInclusive) break
            matches += nextMs
            cursor = next
            // Safety net — should never happen but bail if we somehow loop > 10000.
            if (matches.size > 10_000) break
        }
        return matches
    }
}
