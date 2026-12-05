package me.rerere.rikkahub.service

import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 8.1 - a tool stopped by the user must not claim "cancelled before execution"
 * once execution had started: the interrupted shape + Denied approval state blocks a
 * silent re-run of a possibly-landed side effect.
 */
class ChatToolCancelStateTest {

    private fun tool(startedAt: Long? = null): UIMessagePart.Tool = UIMessagePart.Tool(
        toolCallId = "call-1",
        toolName = "write_text_file",
        input = "{}",
        output = emptyList(),
        approvalState = ToolApprovalState.Pending,
        executionStartedAt = startedAt,
    )

    @Test
    fun `stop before execution is honestly cancelled`() {
        val out = cancelledToolByUser(tool(startedAt = null))
        val text = (out.output.single() as UIMessagePart.Text).text
        assertTrue("cancelled before execution stays the cancelled shape", text.contains("\"status\":\"cancelled\""))
        assertTrue(out.approvalState is ToolApprovalState.Pending)
    }

    @Test
    fun `stop mid-execution is interrupted and denied`() {
        val out = cancelledToolByUser(tool(startedAt = 123L))
        val text = (out.output.single() as UIMessagePart.Text).text
        assertTrue("mid-execution stops say interrupted", text.contains("\"status\":\"interrupted\""))
        assertTrue(
            "Denied blocks the model from silently re-running a possibly-landed side effect",
            out.approvalState is ToolApprovalState.Denied,
        )
    }

    @Test
    fun `recovery shape matches the mid-execution shape`() {
        val out = interruptedTool(tool())
        val text = (out.output.single() as UIMessagePart.Text).text
        assertTrue(text.contains("\"status\":\"interrupted\""))
        assertTrue(out.approvalState is ToolApprovalState.Denied)
    }
}
