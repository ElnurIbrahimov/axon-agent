package me.rerere.rikkahub.ui.pages.chat

import me.rerere.rikkahub.data.model.Conversation
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.uuid.Uuid

class ConversationListIndexTest {

    private val a = Conversation.ofId(Uuid.random())
    private val b = Conversation.ofId(Uuid.random())

    @Test
    fun `the drawer scrolls to the open chat itself, not the row above it`() {
        val items = listOf(
            ConversationListItem.SectionHeader(ChatSection.entries.first()),
            ConversationListItem.Item(a),
            ConversationListItem.Item(b),
        )

        // The drawer's header is the list's first row.
        assertEquals(3, lazyIndexOfConversation(items, b.id, hasHeader = true))
        assertEquals(2, lazyIndexOfConversation(items, b.id, hasHeader = false))
        assertEquals(-1, lazyIndexOfConversation(items, Uuid.random(), hasHeader = true))
    }
}
