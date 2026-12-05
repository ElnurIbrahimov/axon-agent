package me.rerere.rikkahub.ui.components.message

import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * Regression coverage for the chat renderer's `remember(partsKey)` content key.
 *
 * The previous key (`size + tailHash`) only invalidated on tail edits — a tool part in
 * the MIDDLE of the list changing state (Auto -> Pending, or folding its output back
 * after execution) produced the same key, so the grouped render stayed stale and the
 * tool rendered stuck "running". [partsContentKey] must fold every part.
 */
class PartsContentKeyTest {

    private fun text(s: String) = UIMessagePart.Text(s)

    private fun tool(id: String, state: ToolApprovalState) = UIMessagePart.Tool(
        toolCallId = id,
        toolName = "tool",
        input = "{}",
        output = emptyList(),
        approvalState = state,
    )

    @Test
    fun `identical part lists produce equal keys`() {
        val a = listOf(text("hi"), tool("t1", ToolApprovalState.Auto), text("tail"))
        val b = listOf(text("hi"), tool("t1", ToolApprovalState.Auto), text("tail"))
        assertEquals(partsContentKey(a), partsContentKey(b))
    }

    @Test
    fun `changing a non-tail tool state changes the key`() {
        val before = listOf(text("hi"), tool("t1", ToolApprovalState.Auto), text("tail"))
        val after = listOf(text("hi"), tool("t1", ToolApprovalState.Pending), text("tail"))
        assertNotEquals(
            "a mid-list tool state change MUST invalidate the grouping key",
            partsContentKey(before),
            partsContentKey(after),
        )
    }

    @Test
    fun `editing a non-tail text part changes the key`() {
        val before = listOf(text("first"), text("second"))
        val after = listOf(text("first edited"), text("second"))
        assertNotEquals(partsContentKey(before), partsContentKey(after))
    }

    @Test
    fun `appending a part changes the key`() {
        val before = listOf(text("a"))
        val after = listOf(text("a"), text("b"))
        assertNotEquals(partsContentKey(before), partsContentKey(after))
    }
}
