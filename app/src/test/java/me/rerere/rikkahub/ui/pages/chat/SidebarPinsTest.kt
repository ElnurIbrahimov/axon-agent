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
        // Journal left More (Phase H), the Translator page was removed, and People and Ideas are tabs
        // of the Me page (its own sidebar row): an old pin on any of them is skipped like any unknown key.
        val pinned = pinnedDestinations(
            listOf(
                pinKey(Screen.Entities), pinKey(Screen.Stats), "Gone", pinKey(Screen.Journal),
                pinKey(Screen.Translator), pinKey(Screen.Ideas), pinKey(Screen.ImageGen),
            ),
            sidebarMoreDestinations,
        )
        assertEquals(listOf(Screen.Stats, Screen.ImageGen), pinned.map { it.screen })
        assertTrue(sidebarMoreDestinations.all { pinKey(it.screen).isNotBlank() })
    }
}
