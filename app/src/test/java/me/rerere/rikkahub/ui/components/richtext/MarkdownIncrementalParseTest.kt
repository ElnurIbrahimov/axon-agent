package me.rerere.rikkahub.ui.components.richtext

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * improve-10 M04 - the incremental (stable-prefix + tail) parse a streaming reply is drawn from.
 * B6: the HTML renderer's copy of it is gone with that renderer; these run on MarkdownBlock's.
 */
class MarkdownIncrementalParseTest {

    /** The blocks a render draws, as text: finished ones, then the one still being written. */
    private fun MarkdownRender.blockTexts(text: String): List<String> =
        finished.map { it.text } + listOfNotNull(live?.let { text.substring(it.start) })

    @Test
    fun `no boundary inside an open fence`() {
        val content = "para one\n\n```kotlin\nval a = 1\n\nval b = 2\n"
        assertEquals(-1, lastStableBoundary(content))
    }

    @Test
    fun `boundary avoids list-item neighborhoods`() {
        val content = "- item one\n\n- item two\n\nplain paragraph here\n\nmore text keeps coming"
        val b = lastStableBoundary(content)
        assertTrue(b >= 0)
        assertTrue(
            "the chosen boundary must not sit between the list items",
            content.substring(b).trim().startsWith("more text"),
        )
    }

    @Test
    fun `incremental tail parse matches the full parse text`() {
        val state = MarkdownStreamState()
        val v1 = "First paragraph, long enough to exceed the minimum prefix threshold. ".repeat(12) +
            "\n\nSecond paragraph starts."
        parseMarkdownRender(v1, state)
        assertEquals("the first paragraph is kept as the stable prefix", v1.substring(0, lastStableBoundary(v1)), state.prefix)
        val v2 = v1 + " It grows with more words and then ends."
        assertEquals(parseMarkdownRender(v2).blockTexts(v2), parseMarkdownRender(v2, state).blockTexts(v2))
    }

    @Test
    fun `short content takes the full path`() {
        val state = MarkdownStreamState()
        val render = parseMarkdownRender("tiny **bold** text", state)
        assertEquals("", state.prefix)
        assertTrue(render.finished.isEmpty())
        assertEquals(0, render.live!!.start)
    }

    @Test
    fun `a prefix rewrite invalidates the cache`() {
        val state = MarkdownStreamState()
        parseMarkdownRender("P".repeat(600) + "\n\ntail one", state)
        val rewritten = "Q".repeat(600) + "\n\ntail two"
        val render = parseMarkdownRender(rewritten, state)
        assertEquals("Q".repeat(600) + "\n\n", render.finished.single().text)
        assertEquals("tail two", rewritten.substring(render.live!!.start))
    }
}
