package me.rerere.rikkahub.service

import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * Where a regenerate stands when its attempt ends: written (its retries are an ordinary turn on
 * the new reply), not written yet (a retry keeps the range), or neither (retries keep today's way).
 */
class RegenerateLandedTest {

    private val question = UIMessage.user("what's on Dana's list?")
    private val oldAnswer = UIMessage.assistant("milk and eggs")
    private val nextQuestion = UIMessage.user("and for Leonie?")
    private val nextAnswer = UIMessage.assistant("bread")
    private val newAnswer = UIMessage.assistant("milk, eggs and tea")

    private fun chat(vararg nodes: MessageNode) = Conversation.ofId(Uuid.random()).copy(messageNodes = nodes.toList())

    private val before = setOf(question.id, oldAnswer.id, nextQuestion.id, nextAnswer.id)

    @Test
    fun `the old answer still standing after the range means nothing was written`() {
        val untouched = chat(
            MessageNode.of(question),
            MessageNode.of(oldAnswer).copy(branched = true),
            MessageNode.of(nextQuestion),
            MessageNode.of(nextAnswer),
        )

        assertEquals(false, regenerateLanded(untouched, 0..0, before))
    }

    @Test
    fun `a new version the chat now ends at is written`() {
        val landed = chat(
            MessageNode.of(question),
            MessageNode(messages = listOf(oldAnswer, newAnswer), selectIndex = 1, branched = true),
        )

        assertEquals(true, regenerateLanded(landed, 0..0, before))
    }

    @Test
    fun `a new version with messages still after it is neither`() {
        val unbranched = chat(
            MessageNode.of(question),
            MessageNode(messages = listOf(oldAnswer, newAnswer), selectIndex = 1),
            MessageNode.of(nextQuestion),
        )

        assertNull(regenerateLanded(unbranched, 0..0, before))
    }

    @Test
    fun `a chat that lost the regenerated node is neither`() {
        assertNull(regenerateLanded(chat(MessageNode.of(question)), 0..0, before))
    }
}
