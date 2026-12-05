package me.rerere.rikkahub.service

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.db.entity.ScheduledJobRunEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A provider outage longer than the in-turn retries cost a recurring job its whole slot (for the
 * 07:00 brief, the day), and a job broken for good failed every day forever. A transient failure
 * now earns one delayed retry, and three failed slots in a row pause the job.
 */
class CronRetryAndAutoPauseTest {

    private fun row(slot: Long, started: Long, outcome: String) = ScheduledJobRunEntity(
        id = "row-$started",
        jobId = "job-1",
        mode = "llm",
        scheduledAtMs = slot,
        startedAtMs = started,
        finishedAtMs = started + 1_000L,
        outcome = outcome,
    )

    @Test
    fun `a transient failure of a recurring natural fire earns one retry`() {
        assertTrue(shouldRetryFailedFire("failed", retryable = true, scheduleType = "cron", isManual = false, isRetry = false))
        assertTrue(shouldRetryFailedFire("timed_out", retryable = true, scheduleType = "cron", isManual = false, isRetry = false))
    }

    @Test
    fun `no retry for a lasting failure, a manual run, a retry, a one-time job or a success`() {
        assertFalse(shouldRetryFailedFire("failed", retryable = false, scheduleType = "cron", isManual = false, isRetry = false))
        assertFalse(shouldRetryFailedFire("failed", retryable = true, scheduleType = "cron", isManual = true, isRetry = false))
        assertFalse(shouldRetryFailedFire("failed", retryable = true, scheduleType = "cron", isManual = false, isRetry = true))
        assertFalse(shouldRetryFailedFire("failed", retryable = true, scheduleType = "once", isManual = false, isRetry = false))
        assertFalse(shouldRetryFailedFire("success", retryable = true, scheduleType = "cron", isManual = false, isRetry = false))
    }

    @Test
    fun `only provider and network failures are worth waiting for`() {
        assertTrue(isRetryableFailureKind(ChatErrorKind.NETWORK))
        assertTrue(isRetryableFailureKind(ChatErrorKind.SERVER))
        assertTrue(isRetryableFailureKind(ChatErrorKind.RATE_LIMIT))
        assertTrue(isRetryableFailureKind(ChatErrorKind.TIMEOUT))
        assertFalse(isRetryableFailureKind(ChatErrorKind.AUTH))
        assertFalse(isRetryableFailureKind(ChatErrorKind.PAYMENT))
        assertFalse(isRetryableFailureKind(ChatErrorKind.OTHER))
        assertFalse(isRetryableFailureKind(null))
    }

    @Test
    fun `a fire and its retry count as one failed slot, skips neither count nor break it`() {
        val day = 24 * 60 * 60_000L
        val history = listOf(
            row(slot = 3 * day, started = 3 * day + 15 * 60_000L, outcome = "failed"), // retry of day 3
            row(slot = 3 * day, started = 3 * day, outcome = "failed"),
            row(slot = 2 * day + 1, started = 2 * day + 1, outcome = "skipped_quiet"),
            row(slot = 2 * day, started = 2 * day, outcome = "timed_out"),
            row(slot = day, started = day, outcome = "failed"),
            row(slot = 0L, started = 0L, outcome = "success"),
        )
        assertEquals(3, consecutiveFailedSlots(history))
        assertEquals(0, consecutiveFailedSlots(listOf(row(slot = day, started = day, outcome = "success")) + history))
        assertTrue(consecutiveFailedSlots(history) >= CRON_AUTO_PAUSE_AFTER)
        assertFalse(consecutiveFailedSlots(history.take(2)) >= CRON_AUTO_PAUSE_AFTER)
    }

    @Test
    fun `a job turned back on after a self-pause starts a fresh streak`() {
        val day = 24 * 60 * 60_000L
        val pausedAt = 3 * day + 20 * 60_000L
        val history = listOf(
            row(slot = 5 * day, started = 5 * day, outcome = "failed"), // first failure after re-enable
            row(slot = 3 * day, started = 3 * day, outcome = "failed"),
            row(slot = 2 * day, started = 2 * day, outcome = "failed"),
            row(slot = day, started = day, outcome = "failed"),
        )
        assertEquals(4, consecutiveFailedSlots(history))
        assertEquals(1, consecutiveFailedSlots(history, sinceMs = pausedAt))
        assertFalse(consecutiveFailedSlots(history, sinceMs = pausedAt) >= CRON_AUTO_PAUSE_AFTER)
    }

    @Test
    fun `a run that started a tool is never retried`() {
        val asked = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("brief")))
        val untouched = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Tool(toolCallId = "c1", toolName = "send_sms", input = "{}")),
        )
        val started = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Tool(toolCallId = "c1", toolName = "send_sms", input = "{}", executionStartedAt = 1L)),
        )
        assertFalse(anyToolStarted(listOf(asked)))
        assertFalse(anyToolStarted(listOf(asked, untouched)))
        assertTrue(anyToolStarted(listOf(asked, started)))
    }
}
