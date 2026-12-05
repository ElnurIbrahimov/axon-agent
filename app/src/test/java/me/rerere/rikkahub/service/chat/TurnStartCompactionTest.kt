package me.rerere.rikkahub.service.chat

import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Automatic compaction used to run only after a tool step or a context-limit error, so a
 * text-only stretch never compacted, each turn's first request went out at full size, and a room
 * in its default "everyone at once" mode (whose members never compact mid-wave) never compacted
 * at all: its compaction before each wave was a no-op. The turn-start check fires on the
 * provider's own count for the last request plus what came after it.
 */
class TurnStartCompactionTest {

    private val trigger = 150_000

    /** A reply whose last request carried [lastPrompt] tokens (a multi-step turn sums the rest). */
    private fun reply(lastPrompt: Int, summedPrompt: Int = lastPrompt, speaker: kotlin.uuid.Uuid? = null) = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(UIMessagePart.Text("answer")),
        speakerId = speaker,
        usage = TokenUsage(
            promptTokens = summedPrompt,
            completionTokens = 400,
            totalTokens = summedPrompt + 400,
            lastRequestPromptTokens = lastPrompt,
        ),
    )

    @Test
    fun `a text-only chat already over the trigger compacts before the first request`() {
        val messages = listOf(UIMessage.user("hi"), reply(160_000), UIMessage.user("and now?"))
        assertTrue(overCompactionTriggerAtTurnStart(messages, trigger, compactedAtMs = null))
    }

    @Test
    fun `a pasted document that pushes the request over the trigger counts`() {
        val document = UIMessage.user("x".repeat(80_000 * 4))
        val messages = listOf(UIMessage.user("hi"), reply(100_000), document)
        assertTrue(overCompactionTriggerAtTurnStart(messages, trigger, compactedAtMs = null))
    }

    @Test
    fun `under the trigger nothing happens`() {
        val messages = listOf(UIMessage.user("hi"), reply(100_000), UIMessage.user("and now?"))
        assertFalse(overCompactionTriggerAtTurnStart(messages, trigger, compactedAtMs = null))
    }

    @Test
    fun `a multi-step turn's summed prompt is not the context size`() {
        val messages = listOf(UIMessage.user("hi"), reply(lastPrompt = 90_000, summedPrompt = 600_000), UIMessage.user("next"))
        assertFalse(overCompactionTriggerAtTurnStart(messages, trigger, compactedAtMs = null))
    }

    @Test
    fun `a room over the trigger compacts once before the wave`() {
        val alice = kotlin.uuid.Uuid.random()
        val bob = kotlin.uuid.Uuid.random()
        val messages = listOf(
            UIMessage.user("team, plan the trip"),
            reply(120_000, speaker = alice),
            reply(158_000, speaker = bob),
            UIMessage.user("now the budget"),
        )
        assertTrue(overCompactionTriggerAtTurnStart(messages, trigger, compactedAtMs = null))
    }

    @Test
    fun `a call still waiting for its approval blocks it`() {
        val waiting = reply(160_000).let { r ->
            r.copy(
                parts = r.parts + UIMessagePart.Tool(
                    toolCallId = "c1",
                    toolName = "send_sms",
                    input = "{}",
                    approvalState = ToolApprovalState.Pending,
                ),
            )
        }
        val messages = listOf(UIMessage.user("text mum"), waiting, UIMessage.user("also this"))
        assertFalse(overCompactionTriggerAtTurnStart(messages, trigger, compactedAtMs = null))
    }

    @Test
    fun `a count taken before the stored compaction is not used`() {
        val messages = listOf(UIMessage.user("hi"), reply(160_000), UIMessage.user("and now?"))
        val now = System.currentTimeMillis()
        assertFalse(overCompactionTriggerAtTurnStart(messages, trigger, compactedAtMs = now + 60_000))
        assertTrue(overCompactionTriggerAtTurnStart(messages, trigger, compactedAtMs = now - 60_000))
    }

    @Test
    fun `no measured usage and no trigger mean no turn-start compaction`() {
        val unmeasured = listOf(UIMessage.user("x".repeat(1_000_000)), UIMessage.assistant("ok"))
        assertFalse(overCompactionTriggerAtTurnStart(unmeasured, trigger, compactedAtMs = null))
        val messages = listOf(UIMessage.user("hi"), reply(160_000), UIMessage.user("and now?"))
        assertFalse(overCompactionTriggerAtTurnStart(messages, triggerTokens = null, compactedAtMs = null))
    }
}
