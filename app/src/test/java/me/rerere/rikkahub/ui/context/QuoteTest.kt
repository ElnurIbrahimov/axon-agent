package me.rerere.rikkahub.ui.context

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A piece of a reply quoted into the composer. */
class QuoteTest {

    @Test
    fun `every line is quoted, blank lines stay quoted, ends are trimmed`() {
        assertEquals("> one\n>\n> two", formatQuote("  one\n\ntwo \n"))
    }

    @Test
    fun `a long selection is cut with an ellipsis`() {
        val quote = formatQuote("a".repeat(2_000), maxChars = 1_500)
        assertTrue(quote.endsWith("…"))
        assertEquals(2 + 1_500 + 1, quote.length)
    }

    @Test
    fun `a quoted line is quoted again, as a nested quote`() {
        assertEquals("> > earlier", formatQuote("> earlier"))
    }

    @Test
    fun `the quote goes above what was typed, a blank line between`() {
        assertEquals("> x\n\n", composeQuotedText("> x", ""))
        assertEquals("> x\n\nwhy?", composeQuotedText("> x", "why?"))
    }

    @Test
    fun `read aloud starts where the selection starts, Markdown marks or not`() {
        val reply = listOf("Intro line.", "", "**Setup** takes two steps.", "Then run it.").joinToString("\n")
        assertEquals("Then run it.", readFromHere(reply, "Then run it."))
        // The shown text has no ** marks: the first words still find the place.
        assertEquals("takes two steps.\nThen run it.", readFromHere(reply, "takes two steps. Then run it."))
        assertEquals(reply, readFromHere(reply, "not in the reply at all"))
        assertEquals(reply, readFromHere(reply, "  "))
    }
}
