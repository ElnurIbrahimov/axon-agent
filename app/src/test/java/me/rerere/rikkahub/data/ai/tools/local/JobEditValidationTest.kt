package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * schedule_job validates every field; edit_job applied the same fields with no validation, so an
 * edit could set max_runs past the history cap (the job then fires forever), switch a job to
 * direct mode with a hardline-blocked action, or set an empty or oversized prompt.
 */
class JobEditValidationTest {

    private val job = ScheduledJobEntity(
        id = "j1",
        name = "digest",
        prompt = "summarise the news",
        assistantId = "a1",
        scheduleType = "cron",
        cronExpression = "0 9 * * *",
        createdAtMs = 1L,
        endAtUnixMs = 2L, // long past: a plain rename must still be allowed
    )

    private fun edit(json: String) = Json.parseToJsonElement(json).jsonObject

    @Test
    fun `an edit cannot set max_runs past the history cap`() {
        val obj = edit("""{"id":"j1","max_runs":5000}""")
        assertEquals("max_runs_invalid", validateJobEdit(applyJobEdit(job, obj), obj, listOf("send_sms"))?.code)
    }

    @Test
    fun `an edit cannot add a hardline-blocked direct action`() {
        val obj = edit("""{"id":"j1","mode":"direct","prompt":null,"actions":[{"tool":"termux_run_command","args":{"command":"rm -rf /"}}]}""")
        assertEquals("hardline_blocked", validateJobEdit(applyJobEdit(job, obj), obj, listOf("termux_run_command"))?.code)
    }

    @Test
    fun `a plain rename of an old job still passes`() {
        val obj = edit("""{"id":"j1","name":"morning digest"}""")
        assertNull(validateJobEdit(applyJobEdit(job, obj), obj, emptyList()))
    }

    @Test
    fun `a job is scheduled for the calling assistant only`() {
        assertEquals("a1", scheduleAssistantFor(requested = null, caller = "a1", current = "a9"))
        assertEquals("a1", scheduleAssistantFor(requested = "a1", caller = "a1", current = "a9"))
        assertNull("another assistant's tools are not the caller's to borrow", scheduleAssistantFor("a2", "a1", "a9"))
        assertEquals("unknown caller keeps the old fallback", "a9", scheduleAssistantFor(null, null, "a9"))
    }

    @Test
    fun `a stored max_runs above the history cap is enforced at the cap`() {
        assertEquals(me.rerere.rikkahub.service.MAX_HISTORY_RETENTION, me.rerere.rikkahub.service.effectiveMaxRuns(5_000))
        assertEquals(10, me.rerere.rikkahub.service.effectiveMaxRuns(10))
        assertNull(me.rerere.rikkahub.service.effectiveMaxRuns(null))
    }
}
