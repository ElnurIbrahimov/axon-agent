package me.rerere.rikkahub.ui.pages.setting.scheduledjobs

import java.time.DayOfWeek
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity

/**
 * What the job screen's editor changes: the clock time and weekdays of a repeating job, and the
 * prompt of a model job. Anything else (one-time reminders, every-N-minutes jobs, names, tools)
 * is still changed by asking the assistant.
 */
data class JobEditForm(
    val hour: Int,
    val minute: Int,
    /** The weekdays it runs on; empty (or all seven) means every day. */
    val days: Set<DayOfWeek>,
    /** Null for a direct job, which has no prompt. */
    val prompt: String?,
)

/** The editor's starting form for [job], or null when its schedule is not a clock time on every day or on chosen weekdays. */
fun jobEditFormOf(job: ScheduledJobEntity): JobEditForm? {
    val (time, days) = when (val shape = parseSchedule(job)) {
        is ScheduleShape.DailyAt -> shape.time to emptySet<DayOfWeek>()
        is ScheduleShape.DaysAt -> shape.time to shape.days.toSet()
        else -> return null
    }
    val hour = time.substringBefore(':').toIntOrNull() ?: return null
    val minute = time.substringAfter(':').toIntOrNull() ?: return null
    return JobEditForm(
        hour = hour,
        minute = minute,
        days = days,
        prompt = if (job.mode == "llm") job.prompt.orEmpty() else null,
    )
}

/** The days as cron reads them: every day is the empty set, however it was picked. */
private fun JobEditForm.effectiveDays(): Set<DayOfWeek> = if (days.size == DayOfWeek.entries.size) emptySet() else days

/** The 5-field cron expression for [form]: "M H * * *", or the weekdays by name, Monday first. */
fun cronFor(form: JobEditForm): String {
    val days = form.effectiveDays()
    val dow = if (days.isEmpty()) {
        "*"
    } else {
        DayOfWeek.entries.filter { it in days }.joinToString(",") { it.name.take(3) }
    }
    return "${form.minute} ${form.hour} * * $dow"
}

/**
 * The edit_job fields that differ between [before] and [after]; empty when nothing changed. The
 * expression is only sent when the time or the days really changed, and the prompt only when its
 * text changed beyond spaces at either end: any change to either cancels the job's approvals.
 */
fun jobEditFields(before: JobEditForm, after: JobEditForm): JsonObject = buildJsonObject {
    val timeChanged = after.hour != before.hour || after.minute != before.minute
    if (timeChanged || after.effectiveDays() != before.effectiveDays()) put("cron_expression", cronFor(after))
    val newPrompt = after.prompt?.trim()
    if (newPrompt != null && newPrompt != before.prompt?.trim()) put("prompt", newPrompt)
}

/** "07:05": the editor's time button, without a locale-dependent format call. */
fun jobClockLabel(hour: Int, minute: Int): String =
    "${hour.toString().padStart(2, '0')}:${minute.toString().padStart(2, '0')}"
