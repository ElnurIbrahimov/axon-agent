package me.rerere.rikkahub.service.chat

import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.addGeneratedVersion
import me.rerere.rikkahub.data.model.switchVariant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/** Editing or regenerating an earlier message never throws away what came after it. */
class ChatVersionSemanticsTest {

    private val q1 = UIMessage.user("q1")
    private val a1 = UIMessage.assistant("a1")
    private val q2 = UIMessage.user("q2")
    private val a2 = UIMessage.assistant("a2")
    private val chat = Conversation.ofId(Uuid.random())
        .copy(messageNodes = listOf(q1, a1, q2, a2).map(MessageNode::of))

    private fun Conversation.texts() = currentMessages.map { it.toText() }

    @Test
    fun `editing an earlier question keeps the old answers under the old wording`() {
        val edited = editedConversation(chat, q1.id, UIMessage.user("q1 reworded"))!!
        assertEquals(listOf("q1 reworded"), edited.texts())
        assertEquals(listOf("q1", "a1", "q2", "a2"), edited.switchVariant(0, 0).texts())
    }

    @Test
    fun `correcting a reply keeps the later messages on screen`() {
        val corrected = editedConversation(chat, a1.id, UIMessage.assistant("a1 corrected"))!!
        assertEquals(listOf("q1", "a1 corrected", "q2", "a2"), corrected.texts())
    }

    @Test
    fun `regenerating at a question with a reply after it makes a new version of that reply`() {
        val prepared = prepareUserRegenerate(chat, 0, q1)
        assertEquals(0..0, prepared.messageRange)
        // The new answer is a version of the node right after the range (the node a1 is in).
        val replyNode = prepared.conversation.messageNodes[prepared.messageRange!!.last + 1].id
        val generated = me.rerere.rikkahub.data.ai.ContextCompactionView.mergeGeneratedMessages(
            prepared.conversation,
            listOf(q1, UIMessage.assistant("a1 again")),
            inputSize = 1,
            versionOfNodeId = replyNode,
        )
        assertEquals(listOf("q1", "a1 again"), generated.texts())
        assertEquals(listOf("q1", "a1", "q2", "a2"), generated.switchVariant(1, 0).texts())
    }

    @Test
    fun `regenerating at a question followed by another question keeps the rest as the old version`() {
        val twoQuestions = Conversation.ofId(Uuid.random()).copy(messageNodes = listOf(q1, q2, a2).map(MessageNode::of))
        val prepared = prepareUserRegenerate(twoQuestions, 0, q1)
        assertNull(prepared.messageRange)
        assertEquals(listOf("q1"), prepared.conversation.texts())
        assertEquals(listOf("q1", "q2", "a2"), prepared.conversation.switchVariant(0, 0).texts())
    }

    @Test
    fun `regenerating at the last question just answers it`() {
        val open = Conversation.ofId(Uuid.random()).copy(messageNodes = listOf(MessageNode.of(q1)))
        val prepared = prepareUserRegenerate(open, 0, q1)
        assertNull(prepared.messageRange)
        assertEquals(open, prepared.conversation)
    }

    @Test
    fun `a generated version on a branched node stashes the later messages under the old one`() {
        val nodes = chat.messageNodes.toMutableList()
        nodes[1] = nodes[1].copy(branched = true)
        nodes.addGeneratedVersion(1, UIMessage.assistant("a1 again"))
        assertEquals(2, nodes.size)
        assertTrue(nodes[1].branches.getValue(a1.id).map { it.currentMessage.toText() } == listOf("q2", "a2"))
    }
}
