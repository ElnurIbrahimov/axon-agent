package me.rerere.rikkahub.data.background

import me.rerere.rikkahub.data.db.entity.ScheduledJobRunEntity

/** How one scheduled job kept time over the window. */
data class JobTiming(
    val jobId: String,
    val runs: Int,
    /** Runs that started more than [BACKGROUND_LATE_MS] after their planned time. */
    val late: Int,
    /** Runs that never did their work (skipped, killed, timed out). */
    val missed: Int,
    val medianLateMs: Long,
    val worstLateMs: Long,
)

/** Later than this counts as late: the point where a "daily at 8" job stops feeling like 8. */
const val BACKGROUND_LATE_MS = 15L * 60 * 1000

const val BACKGROUND_WINDOW_MS = 7L * 24 * 60 * 60 * 1000

/** Outcomes where the job did not finish its work; a failure did run, so it is not "missed". */
internal val MISSED_OUTCOMES = setOf("skipped_catchup", "process_killed_replay", "timed_out")

/** Skips the owner's own settings ask for (quiet hours, pause, caps, overlap, cancel): not the phone's doing. */
internal val BY_DESIGN_OUTCOMES =
    setOf("concurrent_skip", "skipped_quiet", "skipped_paused", "skipped_cap", "skipped_daily_cap", "cancelled")

/**
 * Per job, how late its runs since [sinceMs] started and how many were missed, the worst first.
 * Skips by design are left out. A skipped catch-up never started, so it has no lateness.
 */
fun jobTimings(runs: List<ScheduledJobRunEntity>, sinceMs: Long): List<JobTiming> =
    runs.filter { it.scheduledAtMs >= sinceMs && it.outcome !in BY_DESIGN_OUTCOMES }
        .groupBy { it.jobId }
        .map { (jobId, rows) ->
            val lateness = rows.filter { it.outcome != "skipped_catchup" }
                .map { (it.startedAtMs - it.scheduledAtMs).coerceAtLeast(0L) }
                .sorted()
            JobTiming(
                jobId = jobId,
                runs = rows.size,
                late = lateness.count { it > BACKGROUND_LATE_MS },
                missed = rows.count { it.outcome in MISSED_OUTCOMES },
                medianLateMs = if (lateness.isEmpty()) 0L else lateness[lateness.size / 2],
                worstLateMs = lateness.lastOrNull() ?: 0L,
            )
        }
        .sortedWith(compareByDescending<JobTiming> { it.missed + it.late }.thenByDescending { it.worstLateMs })

/** Android's standby buckets, best first; [fromBucket] maps UsageStatsManager values. */
enum class StandbyBucket {
    ACTIVE, WORKING_SET, FREQUENT, RARE, RESTRICTED, UNKNOWN;

    /** True where background work runs often enough for scheduled jobs. */
    val healthy: Boolean get() = this == ACTIVE || this == WORKING_SET || this == FREQUENT

    companion object {
        fun fromBucket(value: Int?): StandbyBucket = when (value) {
            null -> UNKNOWN
            in 1..10 -> ACTIVE
            in 11..20 -> WORKING_SET
            in 21..30 -> FREQUENT
            in 31..40 -> RARE
            in 41..45 -> RESTRICTED
            else -> UNKNOWN
        }
    }
}
