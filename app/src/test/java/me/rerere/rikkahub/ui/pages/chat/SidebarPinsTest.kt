package me.rerere.rikkahub.ui.pages.chat

import me.rerere.rikkahub.Screen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pages pinned from More show on the sidebar in the order pinned; a second long-press unpins. */
class SidebarPinsTest {

    @Test
    fun `pinning toggles and keeps the order`() {
        val one = togglePin(emptyList(), "Journal")
        val two = togglePin(one, "Stats")
        assertEquals(listOf("Journal", "Stats"), two)
        assertEquals(listOf("Stats"), togglePin(two, "Journal"))
    }

    @Test
    fun `pinned keys become the More pages they name, unknown keys are skipped`() {
        // Journal left More (Phase H): an old pin on it is skipped like any unknown key.
        val pinned = pinnedDestinations(listOf(pinKey(Screen.Stats), "Gone", pinKey(Screen.Journal), pinKey(Screen.Entities)), sidebarMoreDestinations)
        assertEquals(listOf(Screen.Stats, Screen.Entities), pinned.map { it.screen })
        assertTrue(sidebarMoreDestinations.all { pinKey(it.screen).isNotBlank() })
    }
}
