package me.rerere.rikkahub.ui.pages.chat

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The empty-chat greeting waits until the chat's saved messages were read. */
class GreetingWaitsTest {

    @Test
    fun `a chat still loading shows no greeting`() {
        assertFalse(showsEmptyChatGreeting(loading = false, loaded = false, empty = true))
    }

    @Test
    fun `a loaded empty chat greets`() {
        assertTrue(showsEmptyChatGreeting(loading = false, loaded = true, empty = true))
    }

    @Test
    fun `a chat with messages or a reply on the way does not`() {
        assertFalse(showsEmptyChatGreeting(loading = false, loaded = true, empty = false))
        assertFalse(showsEmptyChatGreeting(loading = true, loaded = true, empty = true))
    }
}
