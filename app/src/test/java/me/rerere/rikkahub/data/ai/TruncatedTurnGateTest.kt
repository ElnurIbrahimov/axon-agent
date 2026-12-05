package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * audit-2026-10-23 3.3. `UIMessage.wasTruncated()` existed and was persisted, but nothing read it:
 * a reply cut off by the token limit rendered as a finished answer, and — worse — any tool call it
 * carried was executed on arguments that were streamed under a truncated budget.
 *
 * The gate is now `truncatedTurnBlocksTools`; the loop denies the pending calls with a
 * deterministic envelope and ends the turn with stop reason "truncated".
 */
class TruncatedTurnGateTest {

    private fun tool(id: String, executed: Boolean = false) = UIMessagePart.Tool(
        toolCallId = id,
        toolName = "shell_execute",
        input = """{"command":"ls"}""",
        output = if (executed) listOf(UIMessagePart.Text("ok")) else emptyList(),
    )

    private fun assistant(finishReason: String?, parts: List<UIMessagePart>) = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = parts,
        finishReason = finishReason,
    )

    @Test
    fun `a truncated turn with an unexecuted tool is blocked`() {
        val message = assistant("length", listOf(UIMessagePart.Text("half an answ"), tool("c1")))
        assertTrue(truncatedTurnBlocksTools(message))
    }

    @Test
    fun `a truncated turn with no tools is not blocked`() {
        // Nothing to execute: the answer is merely short, and the stop reason carries the news.
        val message = assistant("max_tokens", listOf(UIMessagePart.Text("short")))
        assertFalse(truncatedTurnBlocksTools(message))
    }

    @Test
    fun `a normal turn with a tool call is not blocked`() {
        val message = assistant("tool_calls", listOf(tool("c1")))
        assertFalse(truncatedTurnBlocksTools(message))
    }

    @Test
    fun `an already-executed tool does not block`() {
        val message = assistant("length", listOf(tool("c1", executed = true)))
        assertFalse(truncatedTurnBlocksTools(message))
    }

    @Test
    fun `a missing message blocks nothing`() {
        assertFalse(truncatedTurnBlocksTools(null))
    }

    @Test
    fun `every truncating finish reason is covered`() {
        // The same set wasTruncated() recognises; a provider's spelling that is missed here is a
        // tool that executes on a cut-off reply.
        for (reason in listOf(
            "length", "max_tokens", "MAX_TOKENS", "max_output_tokens", "incomplete",
            "insufficient_system_resource", "aborted",
        )) {
            assertTrue(
                "reason '$reason' must block execution",
                truncatedTurnBlocksTools(assistant(reason, listOf(tool("c1")))),
            )
        }
    }
}
