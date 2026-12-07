package me.rerere.rikkahub.ui.pages.setting.scheduledjobs

import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity
import me.rerere.rikkahub.service.CronJobScheduler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The job screen's editor: which jobs it edits, the cron it writes, and that it sends only what he
 * changed (any change to the stored expression or prompt cancels the job's approvals).
 */
class JobEditFormTest {

    private fun job(
        cron: String? = "30 7 * * *",
        scheduleType: String = "cron",
        mode: String = "llm",
        prompt: String? = "Summarise Dana's overnight messages",
    ) = ScheduledJobEntity(
        id = "job-1",
        name = "Morning summary",
        prompt = prompt,
        assistantId = "assistant-1",
        scheduleType = scheduleType,
        cronExpression = cron,
        atUnixMs = if (scheduleType == "once") 5_000L else null,
        timezone = "UTC",
        createdAtMs = 1L,
        mode = mode,
    )

    @Test
    fun `only repeating jobs at a clock time are edited here`() {
        assertEquals(
            JobEditForm(7, 30, emptySet(), "Summarise Dana's overnight messages"),
            jobEditFormOf(job()),
        )
        assertEquals(
            setOf(DayOfWeek.MONDAY, DayOfWeek.WEDNESDAY),
            jobEditFormOf(job(cron = "0 18 * * MON,WED"))!!.days,
        )
        assertEquals(JobEditForm(0, 0, emptySet(), "Summarise Dana's overnight messages"), jobEditFormOf(job(cron = "@daily")))
        assertNull("a one-time reminder", jobEditFormOf(job(cron = null, scheduleType = "once")))
        assertNull("every 15 minutes", jobEditFormOf(job(cron = "*/15 * * * *")))
        assertNull("an @every job", jobEditFormOf(job(cron = "@every 30m")))
        assertNull("a custom expression", jobEditFormOf(job(cron = "0 9 1-15 * *")))
    }

    @Test
    fun `a direct job has no prompt to edit`() {
        val form = jobEditFormOf(job(mode = "direct", prompt = null))!!
        assertNull(form.prompt)
        assertEquals(setOf("cron_expression"), jobEditFields(form, form.copy(hour = 8)).keys)
    }

    @Test
    fun `the form turns into a five-field cron`() {
        assertEquals("0 8 * * *", cronFor(JobEditForm(8, 0, emptySet(), null)))
        assertEquals(
            "15 6 * * MON,WED,FRI",
            cronFor(JobEditForm(6, 15, setOf(DayOfWeek.FRIDAY, DayOfWeek.MONDAY, DayOfWeek.WEDNESDAY), null)),
        )
        assertEquals("every day picked is every day", "0 8 * * *", cronFor(JobEditForm(8, 0, DayOfWeek.entries.toSet(), null)))
    }

    @Test
    fun `each weekday picked fires on that weekday`() {
        val now = Instant.parse("2026-03-04T12:00:00Z").toEpochMilli()
        for (day in DayOfWeek.entries) {
            val cron = cronFor(JobEditForm(9, 0, setOf(day), null))
            val next = CronJobScheduler.nextRunMs(job(cron = cron), now)
            assertNotNull(cron, next)
            val at = Instant.ofEpochMilli(next!!).atZone(ZoneOffset.UTC)
            assertEquals(cron, day, at.dayOfWeek)
            assertEquals(cron, 9, at.hour)
        }
    }

    @Test
    fun `an unchanged form sends nothing`() {
        val form = jobEditFormOf(job(cron = "0 9 * * MON-FRI"))!!
        assertTrue(jobEditFields(form, form).isEmpty())
        assertTrue("spaces at the ends are not a new prompt", jobEditFields(form, form.copy(prompt = "  ${form.prompt}\n")).isEmpty())
        val daily = jobEditFormOf(job())!!
        assertTrue("all seven days is still every day", jobEditFields(daily, daily.copy(days = DayOfWeek.entries.toSet())).isEmpty())
    }

    @Test
    fun `only what changed is sent`() {
        val form = jobEditFormOf(job())!!
        val newTime = jobEditFields(form, form.copy(hour = 6, minute = 45))
        assertEquals(setOf("cron_expression"), newTime.keys)
        assertEquals("45 6 * * *", newTime["cron_expression"]!!.jsonPrimitive.content)

        val newDays = jobEditFields(form, form.copy(days = setOf(DayOfWeek.SATURDAY)))
        assertEquals("30 7 * * SAT", newDays["cron_expression"]!!.jsonPrimitive.content)

        val newPrompt = jobEditFields(form, form.copy(prompt = "  Summarise Leonie's messages too "))
        assertEquals(setOf("prompt"), newPrompt.keys)
        assertEquals("Summarise Leonie's messages too", newPrompt["prompt"]!!.jsonPrimitive.content)
    }

    @Test
    fun `the time button reads as a clock`() {
        assertEquals("07:05", jobClockLabel(7, 5))
        assertEquals("23:30", jobClockLabel(23, 30))
    }
}
