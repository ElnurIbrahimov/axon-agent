package me.rerere.rikkahub.utils

import org.junit.Assert.assertTrue
import org.junit.Test

/** A reply copied as formatted text keeps its bold, code and lists when pasted into Docs or Word. */
class FormattedCopyTest {

    @Test
    fun `markdown becomes html with its formatting`() {
        val html = markdownToHtml("**bold** and `code`\n\n- one\n- two")
        assertTrue(html, html.contains("<strong>bold</strong>"))
        assertTrue(html, html.contains("<code>code</code>"))
        assertTrue(html, html.contains("<li>"))
    }
}
