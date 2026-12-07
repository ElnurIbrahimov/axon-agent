package me.rerere.rikkahub.service

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.ContextCompactionView
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationCompaction
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.markBranched
import me.rerere.rikkahub.data.model.mergeRestoredSnapshot
import me.rerere.rikkahub.data.model.switchVariant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import kotlin.uuid.Uuid

/**
 * A turn's list written back into the chat (ContextCompactionView.mergeGeneratedMessages): every
 * message lands in its own node, found by id, whatever happened to the chat while the reply was
 * written. A regenerate's answer becomes a version of the node it replaces, once.
 */
class TurnWriteBackTest {

    private fun said(text: String) = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text(text)))
    private fun asked(text: String) = UIMessage.user(text)
    private fun chat(vararg messages: UIMessage) = Conversation.ofId(Uuid.random(), messages = messages.map(MessageNode::of))
    private fun Conversation.texts() = currentMessages.map { it.toText() }
    private fun Conversation.allIds() = messageNodes.flatMap { node -> node.messages.map { it.id } }

    private val hi = asked("Hi, it's Sam")
    private val hello = said("Hello Sam")
    private val ferry = asked("When does the ferry to Leonie's island leave?")

    @Test
    fun `a list that lines up with the chat appends the reply, then updates it in place`() {
        val before = chat(hi, hello, ferry)
        val input = before.currentMessages
        val reply = said("At nine")

        val first = ContextCompactionView.mergeGeneratedMessages(before, input + reply, inputSize = input.size)
        assertEquals(listOf("Hi, it's Sam", "Hello Sam", "When does the ferry to Leonie's island leave?", "At nine"), first.texts())
        before.messageNodes.forEachIndexed { index, node -> assertSame(node, first.messageNodes[index]) }

        val more = reply.copy(parts = listOf(UIMessagePart.Text("At nine, from pier two")))
        val second = ContextCompactionView.mergeGeneratedMessages(first, input + more, inputSize = input.size)
        assertEquals(4, second.messageNodes.size)
        assertEquals("At nine, from pier two", second.messageNodes[3].currentMessage.toText())
        assertEquals(1, second.messageNodes[3].messages.size)
    }

    @Test
    fun `a message brought back mid-reply keeps every message in its own node`() {
        // Sam deleted "Hello Sam", then asked; the reply started from the shorter chat.
        val full = chat(hi, hello, ferry)
        val afterDelete = full.copy(messageNodes = full.messageNodes.filterNot { it.currentMessage.id == hello.id })
        val input = afterDelete.currentMessages
        val reply = said("At nine")
        val streaming = ContextCompactionView.mergeGeneratedMessages(afterDelete, input + reply, inputSize = input.size)
        // He taps Undo while the reply is still being written: the node goes back at its place.
        val restored = streaming.mergeRestoredSnapshot(full)
        val more = reply.copy(parts = listOf(UIMessagePart.Text("At nine, from pier two")))

        val after = ContextCompactionView.mergeGeneratedMessages(restored, input + more, inputSize = input.size)

        assertEquals(
            listOf("Hi, it's Sam", "Hello Sam", "When does the ferry to Leonie's island leave?", "At nine, from pier two"),
            after.texts(),
        )
        assertTrue("one version per node", after.messageNodes.all { it.messages.size == 1 })
        assertEquals("no id twice", after.allIds().size, after.allIds().toSet().size)
    }

    @Test
    fun `a list that leaves a stored message out never moves or versions the rest`() {
        val before = chat(hi, hello, ferry)
        // The list lacks "Hello Sam" (filtered out of what the turn sent).
        val input = listOf(hi, ferry)
        val reply = said("At nine")

        val after = ContextCompactionView.mergeGeneratedMessages(before, input + reply, inputSize = input.size)

        assertEquals(listOf("Hi, it's Sam", "Hello Sam", "When does the ferry to Leonie's island leave?", "At nine"), after.texts())
        assertTrue(after.messageNodes.all { it.messages.size == 1 })
    }

    @Test
    fun `a report posted while the reply is written stays after it`() {
        val before = chat(hi, ferry)
        val input = before.currentMessages
        val reply = said("Checking")
        val started = ContextCompactionView.mergeGeneratedMessages(before, input + reply, inputSize = input.size)
        val report = said("Research report: ferry prices")
        val withReport = started.copy(messageNodes = started.messageNodes + MessageNode.of(report))

        val after = ContextCompactionView.mergeGeneratedMessages(
            withReport, input + reply.copy(parts = listOf(UIMessagePart.Text("Checking: nine o'clock"))), inputSize = input.size,
        )

        assertEquals(listOf("Hi, it's Sam", "When does the ferry to Leonie's island leave?", "Checking: nine o'clock", "Research report: ferry prices"), after.texts())
        assertTrue(after.messageNodes.all { it.messages.size == 1 })
    }

    @Test
    fun `a regenerate adds one version to the node it replaces, later messages stay on an unbranched node`() {
        val old = said("Around nine, I think")
        val later = asked("And back?")
        val before = chat(ferry, old, later)
        val input = listOf(ferry)
        val fresh = said("At nine sharp")

        val first = ContextCompactionView.mergeGeneratedMessages(before, input + fresh, inputSize = 1, versionOfNodeId = before.messageNodes[1].id)
        assertEquals(listOf("When does the ferry to Leonie's island leave?", "At nine sharp", "And back?"), first.texts())
        assertEquals(listOf("Around nine, I think", "At nine sharp"), first.messageNodes[1].messages.map { it.toText() })

        // The next chunk updates the new version; it never adds another one.
        val second = ContextCompactionView.mergeGeneratedMessages(
            first, input + fresh.copy(parts = listOf(UIMessagePart.Text("At nine sharp, pier two"))), inputSize = 1,
            versionOfNodeId = before.messageNodes[1].id,
        )
        assertEquals(2, second.messageNodes[1].messages.size)
        assertEquals("At nine sharp, pier two", second.messageNodes[1].currentMessage.toText())
        // A second new message is appended, never made a version of the node after.
        val extra = said("Want me to book it?")
        val third = ContextCompactionView.mergeGeneratedMessages(
            second, input + second.messageNodes[1].currentMessage + extra, inputSize = 1,
            versionOfNodeId = before.messageNodes[1].id,
        )
        assertEquals(listOf("When does the ferry to Leonie's island leave?", "At nine sharp, pier two", "And back?", "Want me to book it?"), third.texts())
        assertEquals(1, third.messageNodes[2].messages.size)
    }

    @Test
    fun `a regenerate on a branched node keeps the later messages with the old version`() {
        val old = said("Around nine, I think")
        val later = asked("And back?")
        val before = chat(ferry, old, later).markBranched(1)
        val fresh = said("At nine sharp")

        val after = ContextCompactionView.mergeGeneratedMessages(before, listOf(ferry, fresh), inputSize = 1, versionOfNodeId = before.messageNodes[1].id)

        assertEquals(listOf("When does the ferry to Leonie's island leave?", "At nine sharp"), after.texts())
        assertEquals(listOf("When does the ferry to Leonie's island leave?", "Around nine, I think", "And back?"), after.switchVariant(1, 0).texts())
    }

    @Test
    fun `a regenerate whose node is gone appends its answer`() {
        val before = chat(ferry)
        val after = ContextCompactionView.mergeGeneratedMessages(before, listOf(ferry, said("At nine")), inputSize = 1, versionOfNodeId = Uuid.random())
        assertEquals(listOf("When does the ferry to Leonie's island leave?", "At nine"), after.texts())
    }

    @Test
    fun `the summary is never stored`() {
        val nodes = listOf(hi, hello, ferry).map(MessageNode::of)
        val before = Conversation.ofId(Uuid.random(), messages = nodes)
        val compaction = ConversationCompaction(
            conversationId = before.id, summary = "Sam said hi.", tailStartNodeId = nodes[2].id,
            sourceEndNodeId = nodes[1].id, summaryModelId = Uuid.random(), isAuto = true,
            sourceTokenEstimate = 100, createdAt = Instant.now(),
        )
        val view = ContextCompactionView.build(before, compaction)
        val summaryId = view.messages.first().id

        val after = ContextCompactionView.mergeGeneratedMessages(before, view.messages + said("At nine"), inputSize = view.messages.size)

        assertTrue(summaryId !in after.allIds())
        assertEquals(listOf("Hi, it's Sam", "Hello Sam", "When does the ferry to Leonie's island leave?", "At nine"), after.texts())
    }

    @Test
    fun `equal copies keep their nodes and an unchanged list returns the chat itself`() {
        val before = chat(hi, hello, ferry, said("At nine"))
        // A pass at the end of a step copies every message, changed or not.
        val copies = before.currentMessages.map { it.copy(parts = it.parts.toList()) }

        assertSame(before, ContextCompactionView.mergeGeneratedMessages(before, copies, inputSize = 3))
        assertSame(before, ContextCompactionView.mergeGeneratedMessages(before, before.currentMessages, inputSize = 3))
    }

    @Test
    fun `writing the same list twice gives the same chat`() {
        val before = chat(ferry, said("Around nine, I think"))
        val list = listOf(ferry, said("At nine sharp"))
        val once = ContextCompactionView.mergeGeneratedMessages(before, list, inputSize = 1, versionOfNodeId = before.messageNodes[1].id)
        val twice = ContextCompactionView.mergeGeneratedMessages(once, list, inputSize = 1, versionOfNodeId = before.messageNodes[1].id)
        assertSame(once, twice)
        assertEquals(2, twice.messageNodes[1].messages.size)
    }

    @Test
    fun `a retried reply with the same id replaces the empty start of the failed attempt`() {
        val before = chat(hi, ferry)
        val input = before.currentMessages
        val replyId = Uuid.random()
        val emptyStart = UIMessage(id = replyId, role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("")))
        val started = ContextCompactionView.mergeGeneratedMessages(before, input + emptyStart, inputSize = input.size)
        // The retry rewinds to the input, then streams again under the same id.
        val rewound = ContextCompactionView.mergeGeneratedMessages(started, input, inputSize = input.size)
        val answer = UIMessage(id = replyId, role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("At nine")))

        val after = ContextCompactionView.mergeGeneratedMessages(rewound, input + answer, inputSize = input.size)

        assertEquals(listOf("Hi, it's Sam", "When does the ferry to Leonie's island leave?", "At nine"), after.texts())
        assertEquals(1, after.messageNodes.last().messages.size)
    }

    @Test
    fun `a chat emptied while the reply is written is left as it is`() {
        val input = listOf(hi, ferry)
        val blank = Conversation.ofId(Uuid.random())
        val after = ContextCompactionView.mergeGeneratedMessages(blank, input + said("At nine"), inputSize = input.size)
        assertSame(blank, after)
        // A first turn with nothing before it still lands.
        val fresh = Conversation.ofId(Uuid.random())
        assertEquals(listOf("At nine"), ContextCompactionView.mergeGeneratedMessages(fresh, listOf(said("At nine")), inputSize = 0).texts())
    }
}
