package me.rerere.rikkahub.subagent

import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Test

class SubAgentTelemetryTest {

    private fun tool(id: String, executed: Boolean) = UIMessagePart.Tool(
        toolCallId = id,
        toolName = "test_tool",
        input = "{}",
        output = if (executed) listOf(UIMessagePart.Text("ok")) else emptyList(),
    )

    @Test
    fun `counts executed tools and sums usage`() {
        val messages = listOf(
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(tool("t1", executed = true), tool("t2", executed = false)),
                usage = TokenUsage(promptTokens = 100, completionTokens = 20),
            ),
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(tool("t3", executed = true)),
                usage = TokenUsage(promptTokens = 50, completionTokens = 10),
            ),
        )
        val (trips, tokensIn, tokensOut) = childTelemetry(messages)
        assertEquals(2, trips)
        assertEquals(150L, tokensIn)
        assertEquals(30L, tokensOut)
    }

    @Test
    fun `messages without usage or tools contribute nothing`() {
        val messages = listOf(
            UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("hi"))),
        )
        val (trips, tokensIn, tokensOut) = childTelemetry(messages)
        assertEquals(0, trips)
        assertEquals(0L, tokensIn)
        assertEquals(0L, tokensOut)
    }
}
