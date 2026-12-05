package me.rerere.rikkahub.ui.components.richtext

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A line break written as <br> keeps a reply in the normal renderer; real HTML still switches. */
class LineBreakRoutingTest {

    @Test
    fun `a table with line breaks in its cells stays in the normal renderer`() {
        val table = listOf("| a | b |", "|---|---|", "| x<br>y | z<br/>w |").joinToString("\n")
        assertFalse(parseMarkdownRender(table).hasHtml)
    }

    @Test
    fun `other html still goes to the html renderer`() {
        assertTrue(parseMarkdownRender("text with <span style=\"color:red\">red</span>").hasHtml)
        assertTrue(parseMarkdownRender("<div>block</div>").hasHtml)
    }

    @Test
    fun `inline tags stay in the normal renderer`() {
        // R9.5: these switched the whole reply to the HTML renderer (no find-in-chat, no read-along).
        assertFalse(parseMarkdownRender("E = mc<sup>2</sup>, H<sub>2</sub>O, press <kbd>Ctrl</kbd>").hasHtml)
        assertFalse(parseMarkdownRender("<u>under</u> <mark>marked</mark> <b>bold</b> <i>it</i> <s>gone</s>").hasHtml)
    }
}
