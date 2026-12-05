package me.rerere.rikkahub.service

import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.HttpException
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import kotlin.uuid.Uuid

/** A connection that drops after the reply started is picked up where it stopped, twice at most. */
class ResumeAfterDropTest {

    private val q = UIMessage.user("q")
    private val partial = UIMessage.assistant("the first half")
    private val chat = Conversation.ofId(Uuid.random()).copy(messageNodes = listOf(q, partial).map(MessageNode::of))

    @Test
    fun `a dropped or stalled connection counts, a refusal from the provider does not`() {
        assertTrue(isDroppedConnection(SocketTimeoutException("read timed out")))
        assertTrue(isDroppedConnection(IOException("unexpected end of stream")))
        assertTrue(isDroppedConnection(RuntimeException("wrapped", IOException("reset"))))
        assertFalse(isDroppedConnection(HttpException("rate limited", 429)))
        assertFalse(isDroppedConnection(IllegalStateException("bad json")))
    }

    @Test
    fun `this turn's half-written reply is picked up`() {
        assertEquals(partial.id, replyToResume(IOException("reset"), chat, setOf(q.id), attempt = 0, continuing = null))
    }

    @Test
    fun `no more than two tries`() {
        assertNull(replyToResume(IOException("reset"), chat, setOf(q.id), attempt = 2, continuing = null))
    }

    @Test
    fun `nothing written yet, or an earlier reply, is not picked up`() {
        val empty = chat.copy(messageNodes = listOf(MessageNode.of(q), MessageNode.of(UIMessage.assistant(""))))
        assertNull(replyToResume(IOException("reset"), empty, setOf(q.id), attempt = 0, continuing = null))
        assertNull(replyToResume(IOException("reset"), chat, setOf(q.id, partial.id), attempt = 0, continuing = null))
    }

    @Test
    fun `a continuation that drops keeps going`() {
        assertEquals(partial.id, replyToResume(IOException("reset"), chat, setOf(q.id, partial.id), attempt = 1, continuing = partial.id))
    }
}
