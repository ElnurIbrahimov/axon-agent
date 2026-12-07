package me.rerere.rikkahub.ui.pages.chat

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * R9.4: a streamed chunk rebuilt every node of the chat and every display group, so each message
 * on screen was drawn again for each chunk. Only what the chunk changed is new now.
 */
class StreamingNodeReuseTest {

    private val u1 = UIMessage.user("first question")
    private val a1 = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("first answer")))
    private val u2 = UIMessage.user("second question")
    private val a2 = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("Hel")))

    private val chat = Conversation.ofId(Uuid.random(), messages = listOf(u1, a1, u2, a2).map { it.toMessageNode() })
    private val chunk = listOf(u1, a1, u2, a2.copy(parts = listOf(UIMessagePart.Text("Hello"))))

    /** The turn's list written back: the chat as sent (three messages), then the reply. */
    private fun Conversation.written(list: List<UIMessage>) =
        me.rerere.rikkahub.data.ai.ContextCompactionView.mergeGeneratedMessages(this, list, inputSize = 3)

    @Test
    fun `a streamed chunk keeps the nodes of the messages it did not change`() {
        val next = chat.written(chunk)
        (0..2).forEach { assertSame("node $it", chat.messageNodes[it], next.messageNodes[it]) }
        assertEquals("Hello", next.messageNodes[3].currentMessage.toText())
    }

    @Test
    fun `streamed text leaves the chat's cost key alone, a usage changes it`() {
        assertEquals(chatCostKey(chat), chatCostKey(chat.written(chunk)))
        val priced = chat.written(
            listOf(u1, a1, u2, a2.copy(usage = me.rerere.ai.core.TokenUsage(promptTokens = 10, completionTokens = 5))),
        )
        org.junit.Assert.assertNotEquals(chatCostKey(chat), chatCostKey(priced))
    }

    @Test
    fun `the chat list keeps the groups a chunk did not touch`() {
        val before = chat.messageNodes.visibleInChat().groupAutomaticCompactionMessages()
        val after = chat.written(chunk).messageNodes.visibleInChat().groupAutomaticCompactionMessages(before)
        (0..2).forEach { assertSame("group $it", before[it], after[it]) }
        assertNotSame(before[3], after[3])
        assertEquals("Hello", after[3].displayMessage.toText())
    }
}
