package me.rerere.rikkahub.service

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.finishPendingTools
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Assert.assertNull

/**
 * deep-10 10-F11 - behaviour pins for the stop / boot-repair tool semantics that were
 * previously only covered by source-text scans of ChatService. The repair transforms are
 * top-level and pure; the wiring around them (stopGeneration -> pause + repairPendingTools
 * under NonCancellable; boot sweep -> finishInterruptedPendingTools) needs a live service
 * + Android runtime and stays pinned by Phase8WiringTest / ChatDurabilityTest (accepted).
 */
class StopToolRepairSemanticsTest {

    private fun tool(
        id: String,
        state: ToolApprovalState = ToolApprovalState.Pending,
        output: List<UIMessagePart> = emptyList(),
        startedAt: Long? = null,
    ) = UIMessagePart.Tool(
        toolCallId = id,
        toolName = "tap",
        input = "{}",
        output = output,
        approvalState = state,
        executionStartedAt = startedAt,
    )

    private fun outputText(tool: UIMessagePart.Tool): String =
        tool.output.filterIsInstance<UIMessagePart.Text>().single().text

    @Test
    fun `stopping before execution records an honest cancelled shape and clears pending`() {
        val message = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(tool("c1")))
        assertTrue(message.hasPendingToolPart())

        val repaired = message.finishPendingTools(::cancelledToolByUser)

        assertFalse(repaired.hasPendingToolPart())
        val repairedTool = repaired.parts.filterIsInstance<UIMessagePart.Tool>().single()
        assertEquals(
            """{"status":"cancelled","error":"Generation cancelled by user before tool execution completed."}""",
            outputText(repairedTool),
        )
    }

    @Test
    fun `stopping mid-execution takes the interrupted shape and blocks a silent re-run`() {
        val started = tool("c2", startedAt = 1_234_567L)

        val repaired = cancelledToolByUser(started)

        assertEquals(
            """{"status":"interrupted","error":"The previous generation ended before this tool completed. No tool execution was resumed automatically."}""",
            outputText(repaired),
        )
        assertEquals(
            ToolApprovalState.Denied(
                "Previous generation interrupted before tool execution completed",
                me.rerere.ai.ui.DenialSource.INTERRUPTED,
            ),
            repaired.approvalState,
        )
        val message = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(repaired))
        assertFalse(message.hasPendingToolPart())
    }

    @Test
    fun `repair leaves terminal states alone and only rewrites the cancellable tool`() {
        val hardlineDenied = tool("d1", state = ToolApprovalState.Denied("blocked by hardline floor"))
        val approvedNeverRan = tool("a1", state = ToolApprovalState.Approved)
        val executed = tool(
            "e1",
            state = ToolApprovalState.Approved,
            output = listOf(UIMessagePart.Text("done")),
        )
        val message = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(hardlineDenied, approvedNeverRan, executed),
        )

        val repaired = message.finishPendingTools(::cancelledToolByUser)
        val parts = repaired.parts.filterIsInstance<UIMessagePart.Tool>()

        assertSame("a hardline denial keeps its own reason", hardlineDenied, parts[0])
        assertTrue(
            "approved-but-never-started gets the cancelled record",
            outputText(parts[1]).contains("\"status\":\"cancelled\""),
        )
        assertTrue("...and counts as executed afterwards", parts[1].isExecuted)
        assertSame("executed tools are untouched", executed, parts[2])
    }

    @Test
    fun `an untouched message is returned as the same instance`() {
        val executed = tool("e2", state = ToolApprovalState.Approved, output = listOf(UIMessagePart.Text("done")))
        val message = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(executed))

        assertSame(message, message.finishPendingTools(::cancelledToolByUser))
    }

    @Test
    fun `approved-never-ran tools are flipped before a send so they cannot ghost`() {
        // deep-10 01-F1 - once the next user message lands, an Approved-unexecuted tool is
        // no longer the last message: the resume path can never run it and providers drop
        // it from the wire. The pre-send transform must convert it to the interrupted envelope.
        val stale = tool("a1", state = ToolApprovalState.Approved)
        val executed = tool("e1", state = ToolApprovalState.Approved, output = listOf(UIMessagePart.Text("done")))
        val denied = tool("d1", state = ToolApprovalState.Denied("hardline"))

        val message = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(stale, executed, denied))
        val repaired = requireNotNull(message.closeStaleApprovedTools())

        val byId = repaired.parts.filterIsInstance<UIMessagePart.Tool>().associateBy { it.toolCallId }
        assertEquals(
            ToolApprovalState.Denied(
                "Previous generation interrupted before tool execution completed",
                me.rerere.ai.ui.DenialSource.INTERRUPTED,
            ),
            byId.getValue("a1").approvalState,
        )
        assertTrue(outputText(byId.getValue("a1")).contains("interrupted"))
        // Executed + already-terminal siblings are untouched.
        assertSame(executed, byId.getValue("e1"))
        assertSame(denied, byId.getValue("d1"))
    }

    @Test
    fun `nothing stale returns null so the send path skips the write`() {
        val message = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(tool("p1")))
        assertNull(message.closeStaleApprovedTools())
    }
}
