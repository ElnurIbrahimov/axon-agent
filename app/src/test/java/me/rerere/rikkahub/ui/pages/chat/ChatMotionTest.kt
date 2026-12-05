package me.rerere.rikkahub.ui.pages.chat

import me.rerere.rikkahub.ui.components.message.replyRevealTailMs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/** Messages that arrive while the chat is open rise in; the done tick lands with the last words. */
class ChatMotionTest {

    @Test
    fun `only messages that arrive while the chat is open get an entrance`() {
        val a = Uuid.random()
        val b = Uuid.random()
        assertTrue(newGroupIds(known = emptySet(), current = listOf(a)).isEmpty())
        assertEquals(listOf(b), newGroupIds(known = setOf(a), current = listOf(a, b)))
    }

    @Test
    fun `the done tick waits for the last revealed words`() {
        // Five 50 ms flush ticks (was five 66 ms ticks).
        assertEquals(250L, replyRevealTailMs())
    }
}
