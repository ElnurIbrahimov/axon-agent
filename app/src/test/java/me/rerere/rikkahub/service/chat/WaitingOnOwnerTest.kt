package me.rerere.rikkahub.service.chat

import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/** U1 - a chat waits on the owner while its newest reply has a step to approve or a question. */
class WaitingOnOwnerTest {

    private val id = Uuid.random()

    private fun call(
        name: String,
        state: ToolApprovalState,
        input: String = "{}",
        output: List<UIMessagePart> = emptyList(),
    ) = UIMessagePart.Tool(toolCallId = "$name-1", toolName = name, input = input, output = output, approvalState = state)

    @Test
    fun `a reply with steps to approve waits, first step first`() {
        val parts = listOf(
            UIMessagePart.Text("On it."),
            call("send_sms", ToolApprovalState.Pending),
            call("tap", ToolApprovalState.Pending),
        )
        val waiting = waitingIn(id, "Groceries", 5L, parts)!!
        assertEquals("send_sms", waiting.tool.toolName)
        assertEquals(2, waiting.count)
        assertFalse(waiting.isQuestion)
        assertEquals(listOf("send_sms-1", "tap-1"), pendingCallIds(parts))
    }

    @Test
    fun `answered, finished or automatic steps do not wait`() {
        assertNull(waitingIn(id, "t", 0L, listOf(call("tap", ToolApprovalState.Approved))))
        assertNull(waitingIn(id, "t", 0L, listOf(call("tap", ToolApprovalState.Auto))))
        assertNull(waitingIn(id, "t", 0L, listOf(call("tap", ToolApprovalState.Pending, output = listOf(UIMessagePart.Text("done"))))))
        assertNull(waitingIn(id, "t", 0L, null))
    }

    @Test
    fun `a question names its first question`() {
        val ask = call("ask_user", ToolApprovalState.Pending, """{"questions":[{"id":"a","question":"Which day suits you?"}]}""")
        val waiting = waitingIn(id, "Trip", 0L, listOf(ask))!!
        assertTrue(waiting.isQuestion)
        assertEquals("Which day suits you?", waiting.question)
    }
}
