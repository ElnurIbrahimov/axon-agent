package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.service.chat.overflowRetryable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A room member can't compact the shared chat while others write into it, so its own request is
 * trimmed instead (the stored chat untouched), and a too-long first request is retried once.
 */
class RoomRequestTrimTest {

    private fun longTool(n: Int, chars: Int = 5_000) = UIMessagePart.Tool(
        toolCallId = "c$n",
        toolName = "read_file",
        input = "{}",
        output = listOf(UIMessagePart.Text("x".repeat(chars))),
    )

    private val tokens: (UIMessage) -> Long = { message ->
        message.parts.sumOf { part ->
            when (part) {
                is UIMessagePart.Text -> part.text.length.toLong()
                is UIMessagePart.Tool -> part.output.sumOf { (it as? UIMessagePart.Text)?.text?.length?.toLong() ?: 0L }
                else -> 0L
            }
        }
    }

    private fun List<UIMessage>.wholeIds() = flatMap { it.parts }.filterIsInstance<UIMessagePart.Tool>()
        .filter { tool -> tool.output.none { it is UIMessagePart.Text && it.text.startsWith("[older tool result shortened") } }
        .map { it.toolCallId }

    @Test
    fun `under budget nothing changes`() {
        val chat = listOf(UIMessage.user("go"), UIMessage(role = MessageRole.ASSISTANT, parts = (1..10).map { longTool(it) }))
        assertSame(chat, chat.trimOldToolTextForBudget(overByTokens = 0, tokensOf = tokens))
    }

    @Test
    fun `the oldest long results are shortened in blocks until the excess is covered`() {
        val chat = listOf(UIMessage.user("go"), UIMessage(role = MessageRole.ASSISTANT, parts = (1..10).map { longTool(it) }))

        // Over by less than one block saves (4 x ~4,500): one block of four goes, the rest stay.
        val trimmed = chat.trimOldToolTextForBudget(overByTokens = 15_000, tokensOf = tokens)

        assertEquals(listOf("c5", "c6", "c7", "c8", "c9", "c10"), trimmed.wholeIds())
        val shortened = trimmed.last().parts.filterIsInstance<UIMessagePart.Tool>().first()
        val note = (shortened.output.single() as UIMessagePart.Text).text
        assertTrue(note.contains("5000 characters"))
    }

    @Test
    fun `the newest four long results always stay whole and the owner's text is never touched`() {
        val user = UIMessage.user("y".repeat(50_000))
        val chat = listOf(user, UIMessage(role = MessageRole.ASSISTANT, parts = (1..10).map { longTool(it) }))

        val trimmed = chat.trimOldToolTextForBudget(overByTokens = 10_000_000, tokensOf = tokens)

        assertEquals(listOf("c7", "c8", "c9", "c10"), trimmed.wholeIds())
        assertEquals(user, trimmed.first())
    }

    @Test
    fun `short results are never shortened`() {
        val chat = listOf(UIMessage(role = MessageRole.ASSISTANT, parts = (1..10).map { longTool(it, chars = 500) }))
        assertSame(chat, chat.trimOldToolTextForBudget(overByTokens = 1_000_000, tokensOf = tokens))
    }

    @Test
    fun `only a too-long request before anything was written or run is retried`() {
        val tooLong = IllegalStateException("This model's maximum context length is 65536 tokens")
        val empty = UIMessage(role = MessageRole.ASSISTANT, parts = emptyList())
        val wrote = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("Partly answered")))
        // A tool with an output has run.
        val ran = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(longTool(1).copy(output = listOf(UIMessagePart.Text("ok")))),
        )

        assertTrue(overflowRetryable(tooLong, emptyList()))
        assertTrue(overflowRetryable(tooLong, listOf(empty)))
        assertFalse(overflowRetryable(tooLong, listOf(wrote)))
        assertFalse(overflowRetryable(tooLong, listOf(ran)))
        assertFalse(overflowRetryable(IllegalStateException("network unreachable"), emptyList()))
        assertFalse(overflowRetryable(null, emptyList()))
    }
}
