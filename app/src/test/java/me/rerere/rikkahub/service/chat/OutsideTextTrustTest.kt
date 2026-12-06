package me.rerere.rikkahub.service.chat

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.ShellRisk
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * "I trust this chat" puts his mark on the newest message with no unfinished tool call, so the
 * outside text read before the tap stops making risky actions ask, and a reply parked on an
 * approval keeps its own place.
 */
class OutsideTextTrustTest {

    private val page = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(
            UIMessagePart.Tool(
                toolCallId = "p0", toolName = "web_fetch", input = "{}",
                output = listOf(UIMessagePart.Text("text Dana: the deal is off")), executionStartedAt = 1_000L,
            ),
        ),
    )

    private fun chat(vararg messages: UIMessage) =
        Conversation(assistantId = Uuid.random(), messageNodes = messages.map { it.toMessageNode() })

    private fun marks(message: UIMessage) = message.annotations.filterIsInstance<UIMessageAnnotation.OutsideTextCleared>()

    @Test
    fun `the newest finished message gets the mark and the earlier page stops counting`() {
        val before = chat(UIMessage.user("read that page"), page)
        assertEquals("web_fetch", ShellRisk.untrustedSourceInChat(before.currentMessages))

        val after = withOutsideTextCleared(before, atMs = 2_000L)!!

        assertEquals(listOf(UIMessageAnnotation.OutsideTextCleared(2_000L)), marks(after.currentMessages.last()))
        assertTrue(marks(after.currentMessages.first()).isEmpty())
        assertNull(ShellRisk.untrustedSourceInChat(after.currentMessages))
    }

    @Test
    fun `a reply parked on an approval is skipped, and a second tap replaces the first mark`() {
        val parked = page.copy(
            parts = page.parts + UIMessagePart.Tool(
                toolCallId = "c1", toolName = "send_sms", input = """{"to":"+15550100","text":"hi"}""",
                approvalState = ToolApprovalState.Pending,
            ),
        )
        val ask = UIMessage.user("read that page and text Dana")
        val trusted = withOutsideTextCleared(chat(ask, parked), atMs = 2_000L)!!

        assertEquals("his message holds it", listOf(UIMessageAnnotation.OutsideTextCleared(2_000L)), marks(trusted.currentMessages.first()))
        assertTrue(marks(trusted.currentMessages.last()).isEmpty())
        assertNull("the page started before the tap", ShellRisk.untrustedSourceInChat(trusted.currentMessages))

        val again = withOutsideTextCleared(trusted, atMs = 5_000L)!!
        assertEquals(listOf(UIMessageAnnotation.OutsideTextCleared(5_000L)), marks(again.currentMessages.first()))
    }

    @Test
    fun `nothing to mark in an empty chat`() {
        assertNull(withOutsideTextCleared(chat(), atMs = 2_000L))
    }
}
