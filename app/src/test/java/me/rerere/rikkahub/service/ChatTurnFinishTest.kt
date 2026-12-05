package me.rerere.rikkahub.service

import kotlinx.datetime.LocalDateTime
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * The moment a reply ends: earlier messages keep their nodes (the screen redraws only what
 * changed), and a room member stopped mid-reply is marked stopped on its own message only.
 */
class ChatTurnFinishTest {

    private val at = LocalDateTime(2026, 11, 23, 12, 0)

    private fun reply(text: String, speaker: Uuid? = null) =
        UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text(text)), speakerId = speaker)

    private fun thinking(text: String) = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(UIMessagePart.Reasoning(reasoning = "hmm", finishedAt = null), UIMessagePart.Text(text)),
    )

    private fun chat(vararg messages: UIMessage) =
        Conversation.ofId(Uuid.random()).copy(messageNodes = messages.map(MessageNode::of))

    @Test
    fun `closing reasoning at the end keeps every node that had none open`() {
        val nodes = chat(UIMessage.user("q1"), reply("a1"), UIMessage.user("q2"), thinking("a2")).messageNodes
        val finished = nodes.withReasoningFinished()
        assertSame(nodes[0], finished[0])
        assertSame(nodes[1], finished[1])
        assertSame(nodes[2], finished[2])
        assertNotSame(nodes[3], finished[3])
        val closed = finished[3].currentMessage.parts.first() as UIMessagePart.Reasoning
        assertNotNull(closed.finishedAt)
    }

    @Test
    fun `an equal copy of a held message is swapped back for the held instance`() {
        val q = UIMessage.user("q")
        val a = reply("a")
        val live = reply("streaming")
        val held = listOf(q, a, live)
        // The image-to-file pass at the end of a step copies every message, changed or not.
        val incoming = listOf(q.copy(parts = q.parts.toList()), a.copy(parts = a.parts.toList()), reply("streaming more"))
        val reused = reuseUnchangedMessages(held, incoming)
        assertSame(q, reused[0])
        assertSame(a, reused[1])
        assertSame(incoming[2], reused[2])
    }

    @Test
    fun `nothing to reuse returns the incoming list itself`() {
        val q = UIMessage.user("q")
        val incoming = listOf(q, reply("new"))
        assertSame(incoming, reuseUnchangedMessages(listOf(q), incoming))
        assertSame(incoming, reuseUnchangedMessages(emptyList(), incoming))
        // Same place, other message: never swapped.
        val other = listOf(UIMessage.user("q"))
        assertSame(other, reuseUnchangedMessages(listOf(q), other))
    }

    @Test
    fun `a member stopped mid-reply gets the stop mark on its own message`() {
        val rex = Uuid.random()
        val juno = Uuid.random()
        val question = UIMessage.user("Hotels?")
        val rexReply = reply("Riviera is", rex)
        val junoReply = reply("Gabala Garden has a pool", juno)
        // Juno wrote after Rex: the chat's last message is a peer's.
        val stamped = withRoomStopMark(chat(question, rexReply, junoReply), ownIds = setOf(rexReply.id), now = at)
        val byId = stamped.currentMessages.associateBy { it.id }
        assertEquals("cancelled", byId.getValue(rexReply.id).stopReason)
        assertEquals(at, byId.getValue(rexReply.id).finishedAt)
        assertNull("a peer's reply is never marked", byId.getValue(junoReply.id).stopReason)
        assertSame(junoReply, byId.getValue(junoReply.id))
    }

    @Test
    fun `a reply that already says why it stopped, or nothing written, is left alone`() {
        val own = reply("done").copy(stopReason = "turn_budget")
        val conversation = chat(UIMessage.user("q"), own)
        assertSame(conversation, withRoomStopMark(conversation, setOf(own.id), now = at))
        assertSame(conversation, withRoomStopMark(conversation, emptySet(), now = at))
        // A member stopped before anything of it was on screen owns nothing in the chat.
        assertSame(conversation, withRoomStopMark(conversation, setOf(Uuid.random()), now = at))
    }

    @Test
    fun `only the member's last message is marked, with its finish time kept`() {
        val earlierAt = LocalDateTime(2026, 11, 23, 11, 59)
        val first = reply("part one").copy(finishedAt = earlierAt)
        val second = reply("part two").copy(finishedAt = earlierAt)
        val stamped = withRoomStopMark(chat(UIMessage.user("q"), first, second), setOf(first.id, second.id), now = at)
        val byId = stamped.currentMessages.associateBy { it.id }
        assertNull(byId.getValue(first.id).stopReason)
        assertEquals("cancelled", byId.getValue(second.id).stopReason)
        assertEquals(earlierAt, byId.getValue(second.id).finishedAt)
    }
}
