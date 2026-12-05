package me.rerere.rikkahub.ui.components.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The one-row idle composer, the edit banner's snippet, and prices on the picker's grey line. */
class ComposerCalmTest {

    @Test
    fun `the composer is one row only when idle in a running chat`() {
        assertTrue(composerCompact(allowed = true, focused = false, empty = true, editing = false))
        assertFalse("an empty chat keeps the full composer", composerCompact(allowed = false, focused = false, empty = true, editing = false))
        assertFalse("tapped: it opens", composerCompact(allowed = true, focused = true, empty = true, editing = false))
        assertFalse("a draft keeps it open", composerCompact(allowed = true, focused = false, empty = false, editing = false))
        assertFalse("editing keeps it open", composerCompact(allowed = true, focused = false, empty = true, editing = true))
    }

    @Test
    fun `the edit banner names the message by its first words`() {
        assertEquals("Where does my brother live?", editingSnippet("  Where does my brother live?\nAnd my sister?"))
        assertEquals("One two three", editingSnippet("One   two\tthree"))
        assertEquals(
            "Please remember these facts with the…",
            editingSnippet("Please remember these facts with the memory tool, spelled with Azerbaijani letters."),
        )
        assertNull("an image-only message has no words to show", editingSnippet(" \n "))
    }

    @Test
    fun `prices per million read short`() {
        assertEquals("\$0.27", formatPerMillion(0.27))
        assertEquals("\$1.10", formatPerMillion(1.1))
        assertEquals("\$15", formatPerMillion(15.0))
        assertEquals("\$0.075", formatPerMillion(0.075))
        assertEquals("\$0", formatPerMillion(0.0))
    }
}
