package me.rerere.rikkahub.ui.pages.setting.scheduledjobs

import java.time.DayOfWeek
import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Pure-logic coverage for [parseSchedule] - the structure behind the localized schedule
 * summariser. Rendering (stringResource) is UI-side; these pins lock every cron branch to
 * its shape so a parser regression surfaces as a shape mismatch, not a locale surprise.
 */
class ScheduledJobSummariesTest {

    private fun job(
        scheduleType: String,
        cronExpression: String? = null,
        atUnixMs: Long? = null,
        mode: String = "llm",
    ) = ScheduledJobEntity(
        id = "id",
        name = "name",
        assistantId = "assistant",
        scheduleType = scheduleType,
        cronExpression = cronExpression,
        atUnixMs = atUnixMs,
        createdAtMs = 0L,
        mode = mode,
    )

    @Test fun `a run that went on after his approval counts as one that went well`() {
        val outcomes = listOf("success", "approval_granted", "approval_denied", "approval_expired", "awaiting_approval", "failed", "timed_out")
        assertEquals(listOf("success", "approval_granted"), outcomes.filter(::runWentWell))
    }

    @Test fun `once with and without time`() {
        assertEquals(ScheduleShape.OnceNoTime, parseSchedule(job("once", atUnixMs = null)))
        assertEquals(ScheduleShape.OnceAt(1234L), parseSchedule(job("once", atUnixMs = 1234L)))
    }

    @Test fun `cron macro shortcuts`() {
        assertEquals(ScheduleShape.EveryNHours(1), parseSchedule(job("cron", "@hourly")))
        assertEquals(ScheduleShape.DailyAt("00:00"), parseSchedule(job("cron", "@daily")))
        assertEquals(ScheduleShape.DailyAt("00:00"), parseSchedule(job("cron", "@midnight")))
        assertEquals(ScheduleShape.WeeklyAt("00:00"), parseSchedule(job("cron", "@weekly")))
        assertEquals(ScheduleShape.MonthlyAt("00:00"), parseSchedule(job("cron", "@monthly")))
        assertEquals(ScheduleShape.YearlyAt("00:00"), parseSchedule(job("cron", "@yearly")))
        assertEquals(ScheduleShape.YearlyAt("00:00"), parseSchedule(job("cron", "@annually")))
    }

    @Test fun `at-every passthrough keeps the raw token`() {
        assertEquals(ScheduleShape.AtEvery("30m"), parseSchedule(job("cron", "@every 30m")))
        assertEquals(ScheduleShape.AtEvery("2h"), parseSchedule(job("cron", "@every 2h")))
    }

    @Test fun `every N minutes and hours`() {
        assertEquals(ScheduleShape.EveryNMinutes(1), parseSchedule(job("cron", "*/1 * * * *")))
        assertEquals(ScheduleShape.EveryNMinutes(15), parseSchedule(job("cron", "*/15 * * * *")))
        assertEquals(ScheduleShape.EveryNHours(1), parseSchedule(job("cron", "0 */1 * * *")))
        assertEquals(ScheduleShape.EveryNHours(6), parseSchedule(job("cron", "0 */6 * * *")))
    }

    @Test fun `daily and weekday forms`() {
        assertEquals(ScheduleShape.DailyAt("09:00"), parseSchedule(job("cron", "0 9 * * *")))
        assertEquals(ScheduleShape.DailyAt("23:05"), parseSchedule(job("cron", "5 23 * * *")))
        assertEquals(
            ScheduleShape.DaysAt(listOf(DayOfWeek.MONDAY, DayOfWeek.WEDNESDAY, DayOfWeek.FRIDAY), "09:00"),
            parseSchedule(job("cron", "0 9 * * MON,WED,FRI")),
        )
        assertEquals(
            ScheduleShape.DaysAt(listOf(DayOfWeek.MONDAY, DayOfWeek.WEDNESDAY, DayOfWeek.FRIDAY), "09:00"),
            parseSchedule(job("cron", "0 9 * * 1,3,5")),
        )
    }

    @Test fun `weekday ranges read as the days they cover`() {
        val workweek = listOf(
            DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY, DayOfWeek.THURSDAY, DayOfWeek.FRIDAY,
        )
        assertEquals(ScheduleShape.DaysAt(workweek, "09:00"), parseSchedule(job("cron", "0 9 * * MON-FRI")))
        assertEquals(ScheduleShape.DaysAt(workweek, "07:30"), parseSchedule(job("cron", "30 7 * * 1-5")))
        assertEquals(
            ScheduleShape.DaysAt(listOf(DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY, DayOfWeek.FRIDAY), "09:00"),
            parseSchedule(job("cron", "0 9 * * MON-WED,FRI")),
        )
        assertEquals(
            ScheduleShape.DaysAt(listOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY), "10:00"),
            parseSchedule(job("cron", "0 10 * * SAT,SUN")),
        )
    }

    @Test fun `unrecognised forms fall back to custom`() {
        assertEquals(ScheduleShape.Custom("0 9 1-15 * *"), parseSchedule(job("cron", "0 9 1-15 * *")))
        assertEquals(ScheduleShape.Custom("not a cron"), parseSchedule(job("cron", "not a cron")))
        assertEquals(ScheduleShape.Custom(""), parseSchedule(job("cron", "")))
        assertEquals(ScheduleShape.Custom(""), parseSchedule(job("cron", cronExpression = null)))
        // A range that wraps the week, a step, and a range over all seven days stay as written.
        assertEquals(ScheduleShape.Custom("0 9 * * FRI-MON"), parseSchedule(job("cron", "0 9 * * FRI-MON")))
        assertEquals(ScheduleShape.Custom("0 9 * * 1-5/2"), parseSchedule(job("cron", "0 9 * * 1-5/2")))
        assertEquals(ScheduleShape.Custom("0 9 * * 0-6"), parseSchedule(job("cron", "0 9 * * 0-6")))
    }

    @Test fun `unknown schedule type is raw`() {
        assertEquals(ScheduleShape.Raw("interval"), parseSchedule(job("interval")))
    }
}
