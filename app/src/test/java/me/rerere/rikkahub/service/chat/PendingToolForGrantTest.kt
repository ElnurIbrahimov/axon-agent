package me.rerere.rikkahub.service.chat

import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * audit-2026-10-23 1.3 - an approval decision may only grant the tool that is actually PENDING
 * under the supplied toolCallId. Before this, handleToolApproval wrote the ChatScope/Always
 * grant before it validated anything, keyed on the tool name the CALLER passed in - so a
 * paired web client could POST any pair to /api and install a standing grant for a tool the
 * user was never shown.
 */
class PendingToolForGrantTest {

    private fun tool(
        id: String,
        name: String,
        state: ToolApprovalState = ToolApprovalState.Pending,
        executed: Boolean = false,
    ) = UIMessagePart.Tool(
        toolCallId = id,
        toolName = name,
        input = "{}",
        output = if (executed) listOf(UIMessagePart.Text("done")) else emptyList(),
        approvalState = state,
    )

    @Test
    fun `a decision changes only the pending part when an executed part shares its id`() {
        // Providers can reuse an id across steps (Gemini did until 2026-10-30; some
        // OpenAI-compatible servers still do). The decision must land on the call that is
        // waiting, not rewrite the state of a call that already ran.
        val executed = tool("call-1", "search_web", state = ToolApprovalState.Auto, executed = true)
        val pending = tool("call-1", "search_web")
        val updated = applyApprovalDecision(
            listOf(executed, pending),
            "call-1",
            ToolApprovalState.Denied("no"),
        ).filterIsInstance<UIMessagePart.Tool>()

        assertEquals(ToolApprovalState.Auto, updated[0].approvalState)
        assertEquals(ToolApprovalState.Denied("no"), updated[1].approvalState)
    }

    @Test
    fun `the pending tool is the one that may be granted`() {
        val pending = tool("call-1", "delete_file")
        val resolved = pendingToolForGrant(listOf(pending), "call-1")
        assertEquals("delete_file", resolved?.toolName)
    }

    @Test
    fun `an already-answered tool grants nothing`() {
        val answered = tool("call-1", "delete_file", state = ToolApprovalState.Approved)
        assertNull(pendingToolForGrant(listOf(answered), "call-1"))
    }

    @Test
    fun `an executed tool grants nothing even if its state still reads pending`() {
        val stale = tool("call-1", "delete_file", executed = true)
        assertNull(pendingToolForGrant(listOf(stale), "call-1"))
    }

    @Test
    fun `an unknown tool call id grants nothing`() {
        val pending = tool("call-1", "delete_file")
        assertNull(pendingToolForGrant(listOf(pending), "call-does-not-exist"))
    }

    @Test
    fun `the granted name comes from the pending part, not from the caller`() {
        // The caller may claim any name; only the part's own name can be returned.
        val pending = tool("call-1", "read_battery")
        val resolved = pendingToolForGrant(listOf(pending), "call-1")
        assertEquals("read_battery", resolved?.toolName)
    }

    @Test
    fun `the first pending match wins when several tools share the id space`() {
        val first = tool("call-1", "read_battery")
        val second = tool("call-2", "delete_file")
        val resolved = pendingToolForGrant(listOf(first, second), "call-2")
        assertEquals("delete_file", resolved?.toolName)
    }
}
