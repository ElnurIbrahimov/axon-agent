package me.rerere.ai.provider.providers.claude

import kotlin.time.Clock
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ClaudeReasoningMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toMetadata
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * With thinking on, Claude refuses a tool turn whose final assistant message does not start with
 * a thinking block it can verify. After a mid-turn failover from another provider, or a Stop that
 * cut the signature off, every retry was refused; such a request now goes out with thinking off.
 */
class ClaudeThinkingFallbackTest {

    private fun thinking(signature: String?) = UIMessagePart.Reasoning(
        reasoning = "thought",
        createdAt = Clock.System.now(),
        finishedAt = null,
        metadata = ClaudeReasoningMetadata(signature = signature).toMetadata(),
    )

    private fun tool(id: String) = UIMessagePart.Tool(
        toolCallId = id,
        toolName = "search_web",
        input = "{}",
        output = listOf(UIMessagePart.Text("result")),
    )

    private fun turn(vararg parts: UIMessagePart) = listOf(
        UIMessage.user("go"),
        UIMessage(role = MessageRole.ASSISTANT, parts = parts.toList()),
    )

    @Test
    fun `a tool step with an unsigned or foreign thought needs thinking off`() {
        assertTrue(claudeToolTurnLacksThinking(turn(thinking(""), tool("a"))))
        assertTrue(claudeToolTurnLacksThinking(turn(thinking(null), tool("a"))))
        assertTrue(claudeToolTurnLacksThinking(turn(tool("a"))))
    }

    @Test
    fun `a signed thought on this step keeps thinking on`() {
        assertFalse(claudeToolTurnLacksThinking(turn(thinking("sig"), tool("a"), tool("b"))))
    }

    @Test
    fun `only the latest step counts`() {
        // Step 1 was Claude (signed); step 2 came from a fallback provider with no thinking.
        assertTrue(claudeToolTurnLacksThinking(turn(thinking("sig"), tool("a"), UIMessagePart.Text("next"), tool("b"))))
        // Step 1 came from elsewhere; step 2 is Claude's own, signed.
        assertFalse(claudeToolTurnLacksThinking(turn(tool("a"), thinking("sig"), tool("b"))))
    }

    @Test
    fun `outside a tool loop nothing changes`() {
        assertFalse(claudeToolTurnLacksThinking(turn(thinking(""), UIMessagePart.Text("answer"))))
        assertFalse(claudeToolTurnLacksThinking(listOf(UIMessage.user("hi"))))
    }
}
