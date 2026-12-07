package me.rerere.rikkahub.data.model

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.uuid.Uuid

/** R9.11: which attachments a chat change frees, found from the nodes the change replaced. */
class FilesDroppedByTest {

    private fun withImage(url: String) = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("see"), UIMessagePart.Image(url)))
    private fun text(t: String) = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text(t)))

    private val photo = "file:///data/upload/photo.jpg"
    private val chat = Conversation.ofId(Uuid.random(), messages = listOf(withImage(photo), text("Hel")).map { it.toMessageNode() })

    @Test
    fun `a streamed chunk frees nothing`() {
        val reply = chat.messageNodes[1].currentMessage
        val next = me.rerere.rikkahub.data.ai.ContextCompactionView.mergeGeneratedMessages(
            chat,
            listOf(chat.messageNodes[0].currentMessage, reply.copy(parts = listOf(UIMessagePart.Text("Hello")))),
            inputSize = 1,
        )
        assertEquals("the chunk landed", "Hello", next.messageNodes[1].currentMessage.toText())
        assertEquals(emptyList<String>(), filesDroppedBy(chat, next))
    }

    @Test
    fun `a deleted message frees its image`() {
        val next = chat.copy(messageNodes = chat.messageNodes.drop(1))
        assertEquals(listOf(photo), filesDroppedBy(chat, next))
    }

    @Test
    fun `an image another message still shows is kept`() {
        val next = chat.copy(messageNodes = listOf(withImage(photo).toMessageNode()) + chat.messageNodes.drop(1))
        assertEquals(emptyList<String>(), filesDroppedBy(chat, next))
    }

    @Test
    fun `an image a queued message holds is kept`() {
        val next = chat.copy(messageNodes = chat.messageNodes.drop(1))
        assertEquals(emptyList<String>(), filesDroppedBy(chat, next, stillUsed = setOf(photo)))
    }
}
