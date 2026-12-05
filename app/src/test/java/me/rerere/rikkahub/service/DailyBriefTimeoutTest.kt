package me.rerere.rikkahub.service

import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import me.rerere.rikkahub.data.ai.tools.cappedReasoningLevel
import me.rerere.rikkahub.data.brief.DailyBriefJob
import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * 2026-11-25 - the Daily brief timed out on 19 Nov ("exceeded 9 min") and was never retried: a
 * timed-out run retried only when no tool had started, and the brief always starts tools. It ran
 * at the assistant's own (max) thinking effort, which is what made it slow.
 */
class DailyBriefTimeoutTest {

    private val brief = DailyBriefJob.build(assistantId = "a1", hour = 8, minute = 0, city = "Baku", nowMs = 0L, name = "Daily brief")
    private val ordinary = ScheduledJobEntity(
        id = "job-1", name = "Tidy downloads", prompt = "Tidy my downloads", assistantId = "a1",
        scheduleType = "cron", createdAtMs = 0L, cronExpression = "0 9 * * *",
    )

    private val asked = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("brief")))

    private fun ran(vararg tools: String) = listOf(
        asked,
        UIMessage(
            role = MessageRole.ASSISTANT,
            parts = tools.mapIndexed { i, name ->
                UIMessagePart.Tool(toolCallId = "c$i", toolName = name, input = "{}", executionStartedAt = 1L)
            },
        ),
    )

    private val briefReads = ran("calendar_query", "get_weather", "memory_search", "list_jobs", "get_job_history")

    @Test
    fun `a timed-out daily brief is retried even though tools started, because its tools are read-only`() {
        assertTrue(isDailyBriefJob(brief))
        val retryable = timedOutRunRetryable(isDailyBriefJob(brief), briefReads)
        assertTrue(retryable)
        assertTrue(shouldRetryFailedFire("timed_out", retryable, brief.scheduleType, isManual = false, isRetry = false))
        assertFalse("still once: a retry is not retried", shouldRetryFailedFire("timed_out", retryable, brief.scheduleType, isManual = false, isRetry = true))
    }

    @Test
    fun `an ordinary job that started a tool is still not retried after a timeout`() {
        assertFalse(isDailyBriefJob(ordinary))
        assertFalse(timedOutRunRetryable(isDailyBriefJob(ordinary), briefReads))
        assertFalse(timedOutRunRetryable(isDailyBriefJob(ordinary), ran("send_sms")))
    }

    @Test
    fun `a run that started no tool is retried after a timeout, brief or not`() {
        assertTrue(timedOutRunRetryable(isDailyBriefJob(ordinary), listOf(asked)))
        assertTrue(timedOutRunRetryable(isDailyBriefJob(brief), listOf(asked)))
    }

    @Test
    fun `a brief that started a tool that is not read-only is not retried`() {
        assertFalse(timedOutRunRetryable(true, ran("calendar_query", "post_notification")))
        assertFalse(timedOutRunRetryable(true, ran("mcp__notes__append")))
    }

    @Test
    fun `an unreadable run is never retried`() {
        assertFalse(timedOutRunRetryable(true, null))
        assertFalse(timedOutRunRetryable(false, null))
    }

    @Test
    fun `the daily brief caps its thinking at low and other jobs keep the assistant's level`() {
        assertEquals(ReasoningLevel.LOW, cronReasoningCap(brief))
        assertNull(cronReasoningCap(ordinary))

        assertEquals(ReasoningLevel.LOW, cappedReasoningLevel(ReasoningLevel.MAX, ReasoningLevel.LOW))
        assertEquals(ReasoningLevel.LOW, cappedReasoningLevel(ReasoningLevel.HIGH, ReasoningLevel.LOW))
        assertEquals(ReasoningLevel.LOW, cappedReasoningLevel(ReasoningLevel.MEDIUM, ReasoningLevel.LOW))
        assertEquals(ReasoningLevel.LOW, cappedReasoningLevel(ReasoningLevel.LOW, ReasoningLevel.LOW))
        assertEquals("never turns thinking on", ReasoningLevel.OFF, cappedReasoningLevel(ReasoningLevel.OFF, ReasoningLevel.LOW))
        assertEquals("auto is the provider's own choice", ReasoningLevel.AUTO, cappedReasoningLevel(ReasoningLevel.AUTO, ReasoningLevel.LOW))
        assertEquals("no cap, no change", ReasoningLevel.MAX, cappedReasoningLevel(ReasoningLevel.MAX, null))
    }

    @Test
    fun `the cap lives on the run's conversation only and ends with the run`() {
        val run = Uuid.random()
        val chat = Uuid.random()
        HeadlessConversations.capReasoning(run, ReasoningLevel.LOW)
        assertEquals(ReasoningLevel.LOW, HeadlessConversations.reasoningCap(run))
        assertNull("another chat is untouched", HeadlessConversations.reasoningCap(chat))
        HeadlessConversations.unmark(run)
        assertNull(HeadlessConversations.reasoningCap(run))
    }

    @Test
    fun `a reused brief chat is judged by this run's messages, since its earlier tools were other runs'`() {
        // The brief writes every morning into one chat, where the owner also replies: a memory save
        // or a notification from an earlier day used to make every later timeout non-retryable.
        val earlier = listOf(
            UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("yesterday's brief"))),
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Tool(toolCallId = "old1", toolName = "memory_tool", input = "{}", executionStartedAt = 1L),
                    UIMessagePart.Tool(toolCallId = "old2", toolName = "post_notification", input = "{}", executionStartedAt = 1L),
                ),
            ),
            UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("thanks, remember I'm off on Friday"))),
        )
        val chat = earlier + briefReads
        val before = earlier.mapTo(HashSet()) { it.id }

        assertEquals(briefReads, messagesOfThisRun(chat, before))
        assertTrue(timedOutRunRetryable(true, messagesOfThisRun(chat, before)))
        assertFalse("the whole chat would wrongly block it", timedOutRunRetryable(true, chat))
        assertNull("unreadable stays unreadable", messagesOfThisRun(null, before))
        assertEquals("nothing before: the whole chat is this run's", chat, messagesOfThisRun(chat, emptySet()))
    }
}
