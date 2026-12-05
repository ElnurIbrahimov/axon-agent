package me.rerere.rikkahub.ui.pages.chat

import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.model.Conversation
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.uuid.Uuid

class RegenerateTitleTargetTest {

    @Test
    fun `regenerating a title from the drawer renames that chat, not the open one`() = runBlocking {
        val other = Conversation.ofId(Uuid.random())
        val renamed = mutableListOf<Uuid>()

        regenerateTitle(
            conversation = other,
            force = true,
            load = { id -> Conversation.ofId(id) },
            generate = { id, full, _ -> assertEquals(id, full.id); renamed += id },
        )

        assertEquals(listOf(other.id), renamed)
    }
}
