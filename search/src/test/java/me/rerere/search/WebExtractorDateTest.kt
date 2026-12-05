package me.rerere.search

import me.rerere.search.extract.ExtractMode
import me.rerere.search.extract.WebExtractor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** improve-10 M48 - the extractor reads a publication date off the standard meta surfaces. */
class WebExtractorDateTest {

    private fun extract(html: String) = WebExtractor.extract(
        html = html,
        baseUrl = "https://example.com/post",
        mode = ExtractMode.ARTICLE,
        maxChars = 5_000,
        startIndex = 0,
    )

    @Test
    fun `article published time wins`() {
        val page = extract(
            """<html><head>
               <meta property="article:published_time" content="2026-10-01T08:00:00Z">
               <meta name="date" content="2025-01-01">
               </head><body><article><p>Body text long enough to extract as the article content for the test.</p></article></body></html>""",
        )
        assertEquals("2026-10-01T08:00:00Z", page.publishedDate)
    }

    @Test
    fun `falls back to meta name and time element`() {
        val viaMeta = extract(
            """<html><head><meta name="pubdate" content="2024-05-05"></head><body><p>Body text long enough to extract as content.</p></body></html>""",
        )
        assertEquals("2024-05-05", viaMeta.publishedDate)

        val viaTime = extract(
            """<html><body><article><time datetime="2023-03-03T10:00:00Z">March 3</time><p>Body text long enough to extract as content.</p></article></body></html>""",
        )
        assertEquals("2023-03-03T10:00:00Z", viaTime.publishedDate)
    }

    @Test
    fun `no date surfaces yield null`() {
        val page = extract("""<html><body><p>Just body text, no dates anywhere in this document.</p></body></html>""")
        assertNull(page.publishedDate)
    }
}
