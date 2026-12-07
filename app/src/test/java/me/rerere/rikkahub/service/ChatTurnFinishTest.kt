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
    fun `a Stop marks the turn's own reply and keeps every other node`() {
        val q = UIMessage.user("Book the ferry")
        val answer = reply("Checking the times")
        val conversation = chat(UIMessage.user("Hi"), reply("Hello Sam"), q, answer)
        val stamped = withStopMark(conversation, turnInputIds = setOf(q.id) + conversation.messageNodes.take(2).map { it.currentMessage.id }, continueReplyId = null)
        assertEquals("cancelled", stamped.messageNodes[3].currentMessage.stopReason)
        assertEquals(answer.id, stamped.messageNodes[3].currentMessage.id)
        (0..2).forEach { assertSame(conversation.messageNodes[it], stamped.messageNodes[it]) }
    }

    @Test
    fun `a Stop marks the turn's own reply even when a message follows it`() {
        val q = UIMessage.user("Hotels?")
        val answer = reply("Checking")
        val later = reply("An earlier answer after it")
        val conversation = chat(q, answer, later)
        val stamped = withStopMark(conversation, setOf(q.id, later.id), continueReplyId = null, replyId = answer.id)
        assertEquals("cancelled", stamped.currentMessages[1].stopReason)
        assertNull("the message after it is not this turn's", stamped.currentMessages[2].stopReason)
    }

    @Test
    fun `a Stop leaves an earlier turn's answer alone unless the turn continued it`() {
        val q = UIMessage.user("Book the ferry")
        val answer = reply("Checking the times")
        val conversation = chat(q, answer)
        val inputs = setOf(q.id, answer.id)
        assertSame(conversation, withStopMark(conversation, inputs, continueReplyId = null))
        assertEquals("cancelled", withStopMark(conversation, inputs, continueReplyId = answer.id).currentMessages.last().stopReason)
        // Stopped before the reply started: the chat ends with his message.
        val unanswered = chat(q)
        assertSame(unanswered, withStopMark(unanswered, setOf(q.id), continueReplyId = null))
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
