package me.rerere.rikkahub.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The thinking line's title is read on every streamed chunk of a thought. It walks back over the
 * last few lines only: a thought with no bold title line (DeepSeek-R1, Qwen3) used to split the
 * whole text and compile a Regex for every line, per chunk, on the main thread.
 */
class ThinkingTitleTest {

    @Test
    fun `the newest bold line on its own is the title`() {
        val thought = "**Reading the question**\nIt asks for X.\n\n**Checking the cache**\nThe cache holds Y.\n"
        assertEquals("Checking the cache", thought.extractThinkingTitle())
    }

    @Test
    fun `a title as the last line counts, with or without a line break after it`() {
        assertEquals("Planning", "Some text\n**Planning**".extractThinkingTitle())
        assertEquals("Planning", "Some text\r\n**Planning**\r\n".extractThinkingTitle())
    }

    @Test
    fun `bold inside a sentence is not a title`() {
        assertNull("The **key** point is here.\nAnd more.".extractThinkingTitle())
        assertNull("".extractThinkingTitle())
    }

    @Test
    fun `a blank bold line ends the search with no title`() {
        assertNull("**Earlier**\n** **".extractThinkingTitle())
    }

    @Test
    fun `only the recent lines are searched`() {
        val longAfter = (1..THINKING_TITLE_TAIL_LINES + 10).joinToString("\n") { "line $it of plain thinking" }
        assertNull("**Long ago**\n$longAfter".extractThinkingTitle())
        val shortAfter = (1..THINKING_TITLE_TAIL_LINES - 2).joinToString("\n") { "line $it" }
        assertEquals("Recent", "**Recent**\n$shortAfter".extractThinkingTitle())
    }
}
