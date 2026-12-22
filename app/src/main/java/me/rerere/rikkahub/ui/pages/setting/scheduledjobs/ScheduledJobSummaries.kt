package me.rerere.rikkahub.ui.pages.setting.scheduledjobs

import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import java.text.SimpleDateFormat
import java.time.DayOfWeek
import java.time.Month
import java.time.format.TextStyle
import java.util.Date
import java.util.Locale
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity

/**
 * Structured pretty-print of a job's schedule.
 *
 * [parseSchedule] is pure (pinned by [ScheduledJobSummariesTest]); [summariseSchedule]
 * renders the shape with localized strings. Examples (en):
 *   once at Wed 16:09          (one-shot, future)
 *   once at 7 May 16:09        (one-shot, > 24h away)
 *   every day at 09:00         (cron `0 9 * * *` or @daily)
 *   every 30m                  (cron `@every 30m`)
 *   every Mon, Wed, Fri at 09:00  (cron "0 9 * * MON,WED,FRI")
 *   custom: <expr>             (cron we could not pretty-print)
 */
sealed interface ScheduleShape {
    data object OnceNoTime : ScheduleShape
    data class OnceAt(val atUnixMs: Long) : ScheduleShape
    data class EveryNMinutes(val n: Int) : ScheduleShape
    data class EveryNHours(val n: Int) : ScheduleShape
    data class DailyAt(val time: String) : ScheduleShape
    data class DaysAt(val days: List<DayOfWeek>, val time: String) : ScheduleShape
    data class WeeklyAt(val time: String) : ScheduleShape
    data class MonthlyAt(val time: String) : ScheduleShape
    data class YearlyAt(val time: String) : ScheduleShape
    data class AtEvery(val rest: String) : ScheduleShape
    data class Custom(val expr: String) : ScheduleShape
    data class Raw(val type: String) : ScheduleShape
}

/** Parses a job's schedule into its renderable shape. Pure - no Android dependencies. */
fun parseSchedule(job: ScheduledJobEntity): ScheduleShape = parseSchedule(job.scheduleType, job.atUnixMs, job.cronExpression)

/** [parseSchedule] for a schedule that is not a stored job yet (schedule_job's approval card). */
fun parseSchedule(scheduleType: String, atUnixMs: Long?, cronExpression: String?): ScheduleShape = when (scheduleType) {
    "once" -> atUnixMs?.let { ScheduleShape.OnceAt(it) } ?: ScheduleShape.OnceNoTime
    "cron" -> parseCron(cronExpression?.trim().orEmpty())
    else -> ScheduleShape.Raw(scheduleType)
}

private fun parseCron(expr: String): ScheduleShape {
    if (expr.isEmpty()) return ScheduleShape.Custom(expr)
    when (expr.lowercase()) {
        "@hourly" -> return ScheduleShape.EveryNHours(1)
        "@daily", "@midnight" -> return ScheduleShape.DailyAt("00:00")
        "@weekly" -> return ScheduleShape.WeeklyAt("00:00")
        "@monthly" -> return ScheduleShape.MonthlyAt("00:00")
        "@yearly", "@annually" -> return ScheduleShape.YearlyAt("00:00")
    }
    if (expr.startsWith("@every", ignoreCase = true)) {
        return ScheduleShape.AtEvery(expr.substring("@every".length).trim())
    }
    val parts = expr.split(Regex("\\s+"))
    if (parts.size != 5) return ScheduleShape.Custom(expr)
    val minute = parts[0]
    val hour = parts[1]
    val dom = parts[2]
    val month = parts[3]
    val dow = parts[4]

    // every N min - "*/N * * * *"
    if (hour == "*" && dom == "*" && month == "*" && dow == "*" && minute.matches(Regex("\\*/\\d+"))) {
        val n = minute.removePrefix("*/").toIntOrNull() ?: return ScheduleShape.Custom(expr)
        return ScheduleShape.EveryNMinutes(n)
    }
    // every N hours - "0 */N * * *"
    if (minute == "0" && dom == "*" && month == "*" && dow == "*" && hour.matches(Regex("\\*/\\d+"))) {
        val n = hour.removePrefix("*/").toIntOrNull() ?: return ScheduleShape.Custom(expr)
        return ScheduleShape.EveryNHours(n)
    }
    // every day at HH:MM - "M H * * *"
    if (dom == "*" && month == "*" && minute.toIntOrNull() in 0..59 && hour.toIntOrNull() in 0..23) {
        val time = "%02d:%02d".format(hour.toInt(), minute.toInt())
        if (dow == "*") return ScheduleShape.DailyAt(time)
        // specific weekdays - "MON,WED,FRI" or "1,3,5"
        val days = parseDows(dow) ?: return ScheduleShape.Custom(expr)
        if (days.size in 1..6) return ScheduleShape.DaysAt(days, time)
    }
    return ScheduleShape.Custom(expr)
}

private val DOW_NAMES = mapOf(
    "0" to DayOfWeek.SUNDAY, "7" to DayOfWeek.SUNDAY, "1" to DayOfWeek.MONDAY,
    "2" to DayOfWeek.TUESDAY, "3" to DayOfWeek.WEDNESDAY, "4" to DayOfWeek.THURSDAY,
    "5" to DayOfWeek.FRIDAY, "6" to DayOfWeek.SATURDAY,
    "SUN" to DayOfWeek.SUNDAY, "MON" to DayOfWeek.MONDAY, "TUE" to DayOfWeek.TUESDAY,
    "WED" to DayOfWeek.WEDNESDAY, "THU" to DayOfWeek.THURSDAY, "FRI" to DayOfWeek.FRIDAY,
    "SAT" to DayOfWeek.SATURDAY,
)

/** Cron's weekday numbers, Sunday 0 (and 7) to Saturday 6, for ranges such as MON-FRI or 1-5. */
private val DOW_NUMBERS = mapOf(
    "SUN" to 0, "MON" to 1, "TUE" to 2, "WED" to 3, "THU" to 4, "FRI" to 5, "SAT" to 6,
) + (0..7).associateBy { it.toString() }

/** A list of weekdays and weekday ranges ("MON,WED,FRI", "MON-FRI", "1-3,5"); null for steps and wrapping ranges. */
private fun parseDows(spec: String): List<DayOfWeek>? {
    if (spec.contains("/")) return null
    val parts = spec.split(",").map { it.trim().uppercase() }
    return parts.flatMap { part ->
        if ("-" !in part) return@flatMap listOf(DOW_NAMES[part] ?: return null)
        val bounds = part.split("-")
        if (bounds.size != 2) return null
        val from = DOW_NUMBERS[bounds[0]] ?: return null
        val to = DOW_NUMBERS[bounds[1]] ?: return null
        if (from > to) return null
        (from..to).map { DOW_NAMES.getValue(it.toString()) }
    }.distinct()
}

/**
 * When [job] last fired: the later of its lastRunAtMs (natural fires) and [lastRealRunMs], the
 * start of its newest real run in the history, which is the only trace a manual run leaves.
 */
fun lastFiredMs(job: ScheduledJobEntity, lastRealRunMs: Long?): Long? =
    listOfNotNull(job.lastRunAtMs, lastRealRunMs).maxOrNull()

/** Whether a finished run went well: it did its work, or stopped to ask and went on once he approved it. */
fun runWentWell(outcome: String): Boolean = outcome == "success" || outcome == "approval_granted"

/** Localized one-line summary of the job's schedule. */
@Composable
fun summariseSchedule(job: ScheduledJobEntity): String = summariseSchedule(parseSchedule(job))

@Composable
fun summariseSchedule(schedule: ScheduleShape): String {
    // NonObservableLocale: the locale must come from the composition, not Locale.getDefault().
    val locale = LocalConfiguration.current.locales[0]
    return when (val shape = schedule) {
        ScheduleShape.OnceNoTime -> stringResource(R.string.sched_sum_once_no_time)
        is ScheduleShape.OnceAt -> stringResource(R.string.sched_sum_once_at, formatAbsoluteTime(shape.atUnixMs))
        is ScheduleShape.EveryNMinutes ->
            if (shape.n == 1) stringResource(R.string.sched_sum_every_minute)
            else stringResource(R.string.sched_sum_every_n_min, shape.n)
        is ScheduleShape.EveryNHours ->
            if (shape.n == 1) stringResource(R.string.sched_sum_every_hour)
            else stringResource(R.string.sched_sum_every_n_hours, shape.n)
        is ScheduleShape.DailyAt -> stringResource(R.string.sched_sum_every_day_at, shape.time)
        is ScheduleShape.DaysAt -> stringResource(
            R.string.sched_sum_every_days_at,
            shape.days.joinToString(", ") { it.getDisplayName(TextStyle.SHORT, locale) },
            shape.time,
        )
        is ScheduleShape.WeeklyAt -> stringResource(
            R.string.sched_sum_weekly_at,
            DayOfWeek.SUNDAY.getDisplayName(TextStyle.FULL, locale),
            shape.time,
        )
        is ScheduleShape.MonthlyAt -> stringResource(R.string.sched_sum_monthly_at, shape.time)
        is ScheduleShape.YearlyAt -> stringResource(
            R.string.sched_sum_yearly_at,
            Month.JANUARY.getDisplayName(TextStyle.SHORT, locale),
            shape.time,
        )
        is ScheduleShape.AtEvery -> stringResource(R.string.sched_sum_at_every, shape.rest)
        is ScheduleShape.Custom -> stringResource(R.string.sched_sum_custom, shape.expr)
        is ScheduleShape.Raw -> shape.type
    }
}

/** Localized label for the job's execution mode (chip / row label). */
@Composable
fun modeLabel(job: ScheduledJobEntity): String = when (job.mode) {
    "llm" -> stringResource(R.string.sched_mode_llm)
    "direct" -> stringResource(R.string.sched_mode_direct)
    else -> job.mode
}

private fun formatAbsoluteTime(ms: Long): String {
    val now = System.currentTimeMillis()
    val ageMs = ms - now
    val sameDayCutoff = 24L * 60 * 60 * 1000
    return if (ageMs in 0..sameDayCutoff) {
        SimpleDateFormat("EEE HH:mm", Locale.getDefault()).format(Date(ms))
    } else {
        SimpleDateFormat("d MMM HH:mm", Locale.getDefault()).format(Date(ms))
    }
}

fun formatAbsoluteForDetail(ms: Long): String =
    SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(ms))
