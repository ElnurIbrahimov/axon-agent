package me.rerere.rikkahub.web.routes

import kotlin.uuid.Uuid
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.web.dto.ConversationDto
import me.rerere.rikkahub.web.dto.ConversationNodeUpdateEvent
import me.rerere.rikkahub.web.dto.ConversationSnapshotEvent
import me.rerere.rikkahub.web.dto.MessageDto
import me.rerere.rikkahub.web.dto.MessageNodeDto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W1 - every conversation-stream event carries its sequence as the SSE `id`.
 * W4 - a web edit of a reply is a correction and never regenerates; a question edit does.
 */
class ConversationRouteHelpersTest {

    private fun messageDto(id: String, text: String) = MessageDto(
        id = id,
        role = "ASSISTANT",
        parts = listOf(UIMessagePart.Text(text)),
        createdAt = "2026-12-15T10:00:00",
    )

    private fun dto(vararg nodes: MessageNodeDto) = ConversationDto(
        id = "c1",
        assistantId = "a1",
        title = "Chat",
        messages = nodes.toList(),
        chatSuggestions = emptyList(),
        isPinned = false,
        createAt = 1,
        updateAt = 2,
    )

    @Test
    fun `the first event is a snapshot carrying its sequence as the id`() {
        val current = dto(MessageNodeDto("n1", listOf(messageDto("m1", "hi")), 0))

        val event = conversationStreamEvents(sequence = 1, previous = null, current = current).single()

        assertEquals("snapshot", event.event)
        assertEquals("1", event.id)
        val decoded = JsonInstant.decodeFromString<ConversationSnapshotEvent>(event.data!!)
        assertEquals(1L, decoded.seq)
        assertEquals(current, decoded.conversation)
    }

    @Test
    fun `one changed node is a node update with the next id`() {
        val before = dto(MessageNodeDto("n1", listOf(messageDto("m1", "Hel")), 0))
        val after = dto(MessageNodeDto("n1", listOf(messageDto("m1", "Hello")), 0))

        val event = conversationStreamEvents(sequence = 2, previous = before, current = after).single()

        assertEquals("node_update", event.event)
        assertEquals("2", event.id)
        val decoded = JsonInstant.decodeFromString<ConversationNodeUpdateEvent>(event.data!!)
        assertEquals(2L, decoded.seq)
        assertEquals(0, decoded.nodeIndex)
        assertEquals(after.messages[0], decoded.node)
    }

    @Test
    fun `a change the diff cannot express is a snapshot again, still with an id`() {
        val before = dto(MessageNodeDto("n1", listOf(messageDto("m1", "a")), 0))
        val renamed = dto(MessageNodeDto("n1", listOf(messageDto("m1", "a")), 0)).copy(title = "New title")

        val event = conversationStreamEvents(sequence = 9, previous = before, current = renamed).single()

        assertEquals("snapshot", event.event)
        assertEquals("9", event.id)
    }

    @Test
    fun `an edit of a reply is a correction, an edit of a question regenerates`() {
        val question = UIMessage.user("What is 2+2?")
        val reply = UIMessage.assistant("5")
        val chat = Conversation.ofId(
            id = Uuid.random(),
            messages = listOf(MessageNode.of(question), MessageNode.of(reply)),
        )

        assertTrue(editsAssistantReply(chat, reply.id))
        assertFalse(editsAssistantReply(chat, question.id))
        assertFalse(editsAssistantReply(chat, Uuid.random()))
        assertFalse(editsAssistantReply(null, reply.id))
    }

    @Test
    fun `the version a node shows decides, as in the app`() {
        val first = UIMessage.assistant("draft")
        val second = UIMessage.assistant("better")
        val node = MessageNode(messages = listOf(first, second), selectIndex = 1)
        val chat = Conversation.ofId(id = Uuid.random(), messages = listOf(node))

        assertTrue(editsAssistantReply(chat, first.id))
        assertTrue(editsAssistantReply(chat, second.id))
    }
}
