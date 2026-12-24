package me.rerere.rikkahub.service

import me.rerere.ai.ui.DenialSource
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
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

    private fun call(id: String, state: ToolApprovalState, ran: Boolean = false) = UIMessagePart.Tool(
        toolCallId = id, toolName = "write_file", input = "{\"path\":\"a",
        output = if (ran) listOf(UIMessagePart.Text("ok")) else emptyList(), approvalState = state,
    )
    private val cutState = ToolApprovalState.Denied("generation_failed: IOException: reset", source = DenialSource.GENERATION_FAILED)

    private fun resumed(failure: Throwable, attempt: Int, vararg parts: UIMessagePart): Uuid? {
        val reply = partial.copy(parts = parts.toList())
        return replyToResume(failure, chat.copy(messageNodes = listOf(q, reply).map(MessageNode::of)), setOf(q.id), attempt, continuing = null)
    }

    @Test
    fun `a call that was cut while it was written is asked for again`() {
        val ran = call("1", ToolApprovalState.Auto, ran = true)
        val cut = call("2", cutState)
        assertEquals(partial.id, resumed(IOException("reset"), 0, ran, cut))
        assertEquals("text beside it changes nothing", partial.id, resumed(IOException("reset"), 1, UIMessagePart.Text("Writing it."), cut))
        assertEquals("an overloaded host too", partial.id, resumed(HttpException("overloaded", 503), 0, cut))
        assertNull("twice at most", resumed(IOException("reset"), 2, cut))
        assertNull("a refused key stays refused", resumed(HttpException("bad key", 401), 0, cut))
    }

    @Test
    fun `a call that waits for him, or that he refused, is never asked for again`() {
        val cut = call("2", cutState)
        for (other in listOf(ToolApprovalState.Pending, ToolApprovalState.Approved, ToolApprovalState.Denied("no"))) {
            assertNull("$other", resumed(IOException("reset"), 0, cut, call("3", other)))
        }
        assertNull("it may have run", resumed(IOException("reset"), 0, cut, cut.copy(toolCallId = "3", executionStartedAt = 1L)))
    }

    @Test
    fun `a continuation that drops keeps going`() {
        assertEquals(partial.id, replyToResume(IOException("reset"), chat, setOf(q.id, partial.id), attempt = 1, continuing = partial.id))
    }
}
