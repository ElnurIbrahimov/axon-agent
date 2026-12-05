package me.rerere.ai.ui

import me.rerere.ai.core.MessageRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Ten-lens 01-P1 pin — the recovery repair must close only UNRESUMABLE tools
 * (never-started Auto / Pending); a user-granted Approved tool survives so the
 * resume path can still run it. The full-scope repair keeps its stop semantics
 * (an unexecuted Approved tool is still cancellable by /stop).
 */
class MessageUnresumableRepairTest {

    private fun tool(
        id: String,
        state: ToolApprovalState,
        startedAt: Long? = null,
        output: List<UIMessagePart> = emptyList(),
    ) = UIMessagePart.Tool(
        toolCallId = id,
        toolName = "some_tool",
        input = "{}",
        output = output,
        approvalState = state,
        executionStartedAt = startedAt,
    )

    private fun deny(t: UIMessagePart.Tool) = t.copy(
        output = listOf(UIMessagePart.Text("interrupted")),
        approvalState = ToolApprovalState.Denied("interrupted"),
    )

    private fun messageOf(vararg parts: UIMessagePart) =
        UIMessage(role = MessageRole.ASSISTANT, parts = parts.toList())

    @Test
    fun `approved sibling survives when a never-ran Auto tool triggers the repair`() {
        val message = messageOf(
            tool("auto", ToolApprovalState.Auto),
            tool("approved", ToolApprovalState.Approved),
        )
        val repaired = message.finishUnresumableTools(::deny)
        val byId = repaired.getTools().associateBy { it.toolCallId }
        assertEquals(ToolApprovalState.Denied("interrupted"), byId.getValue("auto").approvalState)
        assertEquals(ToolApprovalState.Approved, byId.getValue("approved").approvalState)
        assertTrue(byId.getValue("approved").output.isEmpty())
    }

    @Test
    fun `pending and never-started auto tools are both closed`() {
        val message = messageOf(
            tool("auto", ToolApprovalState.Auto),
            tool("pending", ToolApprovalState.Pending),
        )
        val repaired = message.finishUnresumableTools(::deny)
        assertEquals(2, repaired.getTools().count { it.approvalState is ToolApprovalState.Denied })
    }

    @Test
    fun `an approved-only message is returned untouched`() {
        val message = messageOf(tool("approved", ToolApprovalState.Approved))
        assertSame(message, message.finishUnresumableTools(::deny))
    }

    @Test
    fun `executed tools are never touched by the repair`() {
        val executedAuto = tool("done", ToolApprovalState.Auto, output = listOf(UIMessagePart.Text("ok")))
        val message = messageOf(executedAuto, tool("pending", ToolApprovalState.Pending))
        val repaired = message.finishUnresumableTools(::deny)
        val byId = repaired.getTools().associateBy { it.toolCallId }
        assertEquals("ok", (byId.getValue("done").output.single() as UIMessagePart.Text).text)
        assertTrue(byId.getValue("pending").approvalState is ToolApprovalState.Denied)
    }

    @Test
    fun `the full-scope repair still flips an unexecuted approved tool for stop semantics`() {
        val message = messageOf(tool("approved", ToolApprovalState.Approved))
        val repaired = message.finishPendingTools {
            it.copy(approvalState = ToolApprovalState.Denied("cancelled by user"))
        }
        assertEquals(
            ToolApprovalState.Denied("cancelled by user"),
            repaired.getTools().single().approvalState,
        )
    }

    @Test
    fun `denied and answered tools keep their terminal state under the full-scope repair`() {
        val message = messageOf(
            tool("denied", ToolApprovalState.Denied("hardline")),
            tool("answered", ToolApprovalState.Answered("42")),
        )
        assertSame(message, message.finishPendingTools(::deny))
    }
}
