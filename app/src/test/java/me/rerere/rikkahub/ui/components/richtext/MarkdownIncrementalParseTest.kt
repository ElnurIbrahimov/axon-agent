package me.rerere.rikkahub.ui.components.richtext

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** improve-10 M04 - the incremental (stable-prefix + tail) markdown parse for streaming. */
class MarkdownIncrementalParseTest {

    private fun normalized(s: String): String = s.replace(Regex("\\s+"), " ").trim()

    private fun org.jsoup.nodes.Node.plainText(): String = when (this) {
        is org.jsoup.nodes.TextNode -> text()
        is org.jsoup.nodes.Element -> text()
        else -> ""
    }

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
        val cache = MarkdownParseCache()
        val v1 = "First paragraph, long enough to exceed the minimum prefix threshold. ".repeat(12) +
            "\n\nSecond paragraph starts."
        parseMarkdownIncremental(v1, cache)
        val v2 = v1 + " It grows with more words and then ends."
        val second = parseMarkdownIncremental(v2, cache)
        val full = normalized(parseMarkdownDocument(v2).body().childNodes().joinToString(" ") { it.plainText() })
        val joined = normalized((second.stable + second.tail).joinToString(" ") { it.plainText() })
        assertEquals(full, joined)
    }

    @Test
    fun `short content takes the full path`() {
        val cache = MarkdownParseCache()
        val parsed = parseMarkdownIncremental("tiny **bold** text", cache)
        assertTrue(parsed.tail.isEmpty())
        assertEquals("tiny bold text", parsed.stable.joinToString("") { it.plainText() })
    }

    @Test
    fun `a prefix rewrite invalidates the cache`() {
        val cache = MarkdownParseCache()
        val v1 = "P".repeat(600) + "\n\ntail one"
        parseMarkdownIncremental(v1, cache)
        val rewritten = "Q".repeat(600) + "\n\ntail two"
        val parsed = parseMarkdownIncremental(rewritten, cache)
        assertEquals("Q".repeat(600), parsed.stable.joinToString("") { it.plainText() })
    }
}
