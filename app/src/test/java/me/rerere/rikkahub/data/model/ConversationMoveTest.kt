package me.rerere.rikkahub.data.model

import kotlin.uuid.Uuid
import me.rerere.ai.ui.SentContext
import me.rerere.ai.ui.UIMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A chat moved to another assistant used to keep each user message's stored context block
 * (UIMessage.sentContext): the old assistant's memories, notes and continuity text went out again
 * with every later request, possibly to another provider. The move now drops them in every version.
 */
class ConversationMoveTest {

    private val block = SentContext(text = "Remembered: the old assistant's notes", base = true, memoryIds = listOf(7))

    @Test
    fun `a chat moved to another assistant keeps no context block in any version`() {
        val asked = UIMessage.user("first question").copy(sentContext = block)
        val reworded = UIMessage.user("first question, reworded").copy(sentContext = block.copy(base = false))
        val stashed = UIMessage.user("a later question").copy(sentContext = block.copy(base = false))
        val node = MessageNode(
            messages = listOf(asked, reworded),
            selectIndex = 1,
            branches = mapOf(asked.id to listOf(MessageNode.of(stashed))),
        )
        val chat = Conversation(assistantId = Uuid.random(), messageNodes = listOf(node, MessageNode.of(UIMessage.assistant("an answer"))))
        val target = Uuid.random()

        val moved = chat.movedToAssistant(target)

        assertEquals(target, moved.assistantId)
        val everyMessage = moved.messageNodes.flatMap { n -> n.messages + n.branches.values.flatten().flatMap { it.messages } }
        assertEquals(4, everyMessage.size)
        assertTrue(everyMessage.all { it.sentContext == null })
        assertEquals(
            "the messages are otherwise as they were",
            chat.messageNodes.map { n -> n.messages.map { it.id to it.toText() } },
            moved.messageNodes.map { n -> n.messages.map { it.id to it.toText() } },
        )
        assertEquals(chat.messageNodes.map { it.selectIndex }, moved.messageNodes.map { it.selectIndex })
    }
}
