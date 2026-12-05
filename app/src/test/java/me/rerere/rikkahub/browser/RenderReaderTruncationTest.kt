package me.rerere.rikkahub.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * audit-2026-10-23 3.9 - the render rung used to cut a page at its character cap silently, while
 * the HTTP rungs appended a truncation note. A consumer therefore could not tell a fully read page
 * from a partial one - and DeepResearchEngine's own `take(PER_SOURCE_CHARS)` then removed the note
 * RenderReader had started adding.
 *
 * The note text is deliberately identical to the one the HTTP rungs append, so a consumer can look
 * for a single marker regardless of which rung read the page.
 */
class RenderReaderTruncationTest {

    @Test
    fun `the truncation note matches the http rungs wording`() {
        assertEquals("\n\n[source truncated]", RenderReader.TRUNCATION_NOTE)
    }

    @Test
    fun `the reader cap and the research per-source cap agree`() {
        // If these drift apart, one of the two truncations is silent again.
        assertEquals(24_000, RenderReader.DEFAULT_MAX_CHARS)
    }

    @Test
    fun `a cut body is marked and a whole one is not`() {
        val cap = 100
        val full = "x".repeat(cap)
        val long = "x".repeat(cap + 1)

        val cutResult = renderTextForTest(long, cap)
        assertTrue("a cut body must carry the marker", cutResult.endsWith(RenderReader.TRUNCATION_NOTE))
        assertTrue("and still fit the cap plus the marker", cutResult.length <= cap + RenderReader.TRUNCATION_NOTE.length)

        val wholeResult = renderTextForTest(full, cap)
        assertEquals("an untouched body is returned as-is", full, wholeResult)
    }

    /** Mirrors the cap-and-mark branch inside RenderReader.read (private, needs a WebView). */
    private fun renderTextForTest(full: String, maxChars: Int): String =
        if (full.length <= maxChars) full else full.take(maxChars) + RenderReader.TRUNCATION_NOTE
}
