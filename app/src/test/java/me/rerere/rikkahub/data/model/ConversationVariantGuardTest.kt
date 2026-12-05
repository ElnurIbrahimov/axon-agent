package me.rerere.rikkahub.data.model

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * deep-10 D1-P2-1 - `Conversation.currentMessages` used to index `selectIndex` raw. A stale
 * variant index (regeneration swaps the list before the index is rewritten) crashed every
 * render path that reads the conversation. `MessageNode.currentMessage` already falls back;
 * the conversation-level projection must do the same.
 */
class ConversationVariantGuardTest {

    private fun message(text: String): UIMessage = UIMessage(
        role = MessageRole.USER,
        parts = listOf(UIMessagePart.Text(text)),
    )

    private fun conversation(vararg nodes: MessageNode): Conversation = Conversation(
        assistantId = Uuid.random(),
        messageNodes = nodes.toList(),
    )

    @Test
    fun `stale selectIndex falls back to the newest variant`() {
        val first = message("first")
        val second = message("second")
        val conv = conversation(
            MessageNode(messages = listOf(first, second), selectIndex = 7),
        )

        assertEquals(listOf(second), conv.currentMessages)
    }

    @Test
    fun `valid selectIndex still selects that variant`() {
        val first = message("first")
        val second = message("second")
        val conv = conversation(
            MessageNode(messages = listOf(first, second), selectIndex = 0),
        )

        assertEquals(listOf(first), conv.currentMessages)
    }

    @Test
    fun `one bad node does not take the other nodes down`() {
        val good = message("good")
        val conv = conversation(
            MessageNode(messages = listOf(good), selectIndex = 0),
            MessageNode(messages = listOf(message("late")), selectIndex = 99),
        )

        assertEquals(
            listOf("good", "late"),
            conv.currentMessages.map { m ->
                m.parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }
            },
        )
    }
}
