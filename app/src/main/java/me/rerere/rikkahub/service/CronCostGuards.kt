package me.rerere.rikkahub.service

import java.time.Instant
import java.time.ZoneId

/**
 * Cron cost control.
 *
 * A short-cadence scheduled job silently becomes a money printer: `@every 1m` with an LLM
 * mode is 1,440 model calls a day. Two guards live here (pure, unit-tested):
 *  - a per-job **daily run cap** (`scheduled_jobs.maxRunsPerDay`) enforced before a fire,
 *  - an **estimate + warning** at save time so the user/model sees the daily call count
 *    before creating a high-frequency job.
 *
 * The global USD spend cap from the audit is NOT here: the app stores no per-call price
 * (provider pricing is not persisted), so a spend number would be invented. The daily call
 * cap is the honest proxy we can enforce with data we actually have.
 */
internal const val CRON_DAILY_ESTIMATE_WARN_THRESHOLD = 48
internal const val CRON_ESTIMATE_SIMULATION_CAP = 1_000

/** Start of the local day containing [nowMs] in [zoneId] (the window the day cap counts). */
internal fun dailyCapStartMs(nowMs: Long, zoneId: ZoneId = ZoneId.systemDefault()): Long =
    Instant.ofEpochMilli(nowMs).atZone(zoneId).toLocalDate().atStartOfDay(zoneId).toInstant().toEpochMilli()

/**
 * When a one-time job that a daily cap skipped runs instead: five minutes into the next local
 * day, after both caps have started counting again.
 */
internal fun capDeferredOnceAtMs(nowMs: Long, zoneId: ZoneId = ZoneId.systemDefault()): Long =
    Instant.ofEpochMilli(nowMs).atZone(zoneId).toLocalDate().plusDays(1).atStartOfDay(zoneId)
        .plusMinutes(5).toInstant().toEpochMilli()

/**
 * Background runs that really began since [sinceMs], scheduled jobs and workflows together
 * (skips and suppressed duplicates excluded): what the global daily cap counts.
 */
internal suspend fun headlessRunsSince(
    cronRuns: me.rerere.rikkahub.data.repository.ScheduledJobRunRepository,
    workflows: me.rerere.rikkahub.workflow.repository.WorkflowRepository,
    sinceMs: Long,
): Int = cronRuns.countRealRunsSince(sinceMs) + workflows.countRealRunsSince(sinceMs)

/** True when the job's daily cap is configured and already reached. 0/null = cap disabled. */
internal fun dailyCapReached(maxRunsPerDay: Int?, runsStartedToday: Int): Boolean {
    val cap = maxRunsPerDay ?: return false
    if (cap <= 0) return false
    return runsStartedToday >= cap
}

/**
 * Estimated LLM/direct calls per day for a schedule. `once` → 1 (informational). Cron
 * `@every N<s|m|h>` is computed from the effective bucketed cadence the parser applies;
 * a real cron expression is simulated over the next 24h (bounded by
 * [CRON_ESTIMATE_SIMULATION_CAP]) with the job's timezone.
 */
internal fun estimateRunsPerDay(
    scheduleType: String,
    cronExpression: String?,
    timezone: String? = null,
    nowMs: Long = System.currentTimeMillis(),
): Int? {
    when (scheduleType) {
        "once" -> return 1
        "cron" -> Unit
        else -> return null
    }
    val expr = cronExpression?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    estimateFromEvery(expr)?.let { return it }
    val zone = runCatching { ZoneId.of(timezone?.takeIf { it.isNotBlank() } ?: ZoneId.systemDefault().id) }
        .getOrDefault(ZoneId.systemDefault())
    val cron = CronExpressionParser.parse(expr).getOrNull() ?: return null
    var cursor = Instant.ofEpochMilli(nowMs).atZone(zone)
    val end = cursor.plusDays(1)
    var count = 0
    while (count < CRON_ESTIMATE_SIMULATION_CAP) {
        val next = CronExpressionParser.nextExecution(cron, cursor) ?: return count
        if (!next.isBefore(end)) break
        count += 1
        cursor = next
    }
    return count
}

/**
 * Mirrors CronExpressionParser.expandEvery so the estimate matches what really fires. The alias
 * becomes a `*\/N` step that restarts every hour (minutes) or day (hours): `*\/45` fires at :00
 * and :45, twice an hour, so `@every 45m` is 48 runs a day, not 32. An even hour step or a day
 * written in minutes or hours (60m, 120m ... 720m, 1440m, 24h) is the schedule its `@every Ns`
 * spelling is. Values the parser rejects have no estimate.
 */
private fun estimateFromEvery(expr: String): Int? {
    if (!expr.startsWith("@every ")) return null
    val duration = expr.removePrefix("@every ").trim()
    if (duration.length < 2) return null
    val value = duration.dropLast(1).toLongOrNull() ?: return null
    if (value <= 0) return null
    fun perHour(minutes: Long) = ((60 + minutes - 1) / minutes).toInt()
    fun perDay(hours: Long) = ((24 + hours - 1) / hours).toInt()
    return when (duration.last()) {
        'm' -> when {
            value <= 59 -> 24 * perHour(value)
            value == 1_440L -> 1
            value % 60 == 0L && value / 60 in setOf(1L, 2, 3, 4, 6, 8, 12) -> perDay(value / 60)
            else -> null
        }
        'h' -> when {
            value <= 23 -> perDay(value)
            value == 24L -> 1
            else -> null
        }
        's' -> when {
            value < 60 -> null
            value < 3_600 -> 24 * perHour((value / 60).coerceIn(1, 59))
            value < 86_400 -> perDay((value / 3_600).coerceIn(1, 23))
            value <= 86_400L * 31 -> 1
            else -> null
        }
        else -> null
    }
}

/**
 * Warning shown at save time (and included in the tool response) when the estimated daily
 * call count crosses [CRON_DAILY_ESTIMATE_WARN_THRESHOLD].
 */
internal fun dailyRunEstimateWarning(
    scheduleType: String,
    cronExpression: String?,
    timezone: String? = null,
    nowMs: Long = System.currentTimeMillis(),
): String? {
    val estimate = estimateRunsPerDay(scheduleType, cronExpression, timezone, nowMs) ?: return null
    if (estimate < CRON_DAILY_ESTIMATE_WARN_THRESHOLD) return null
    return "Estimated cost: this schedule fires about $estimate time(s) per day. " +
        "Add max_runs_per_day to cap it, or widen the cadence."
}
