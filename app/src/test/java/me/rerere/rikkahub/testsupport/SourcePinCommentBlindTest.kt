package me.rerere.rikkahub.testsupport

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * audit-2026-10-27 5.5 - the negative control for comment-blind pins.
 *
 * 27% of this suite asserts on source text. Until now `SourcePin.contains` matched raw text, so
 * commenting out the pinned call kept the pin green - the test proved a string existed in a file,
 * not that the call existed in the code. These cases pin the scanner's edges: comments are
 * invisible, code is not, and a URL or regex inside a literal survives the strip.
 */
class SourcePinCommentBlindTest {

    @Test
    fun `a snippet that only appears in comments does not match`() {
        val source = """
            fun a() = 1
            // markUsed(ids)
            /* markUsed(ids) */
        """.trimIndent()

        assertFalse(
            "a commented-out call must not satisfy a pin",
            SourcePin.contains(source, "markUsed(ids)"),
        )
        assertTrue(
            "containsRaw still sees the comment, for the rare pin that wants it",
            SourcePin.containsRaw(source, "markUsed(ids)"),
        )
    }

    @Test
    fun `real code still matches, and a trailing comment does not hide it`() {
        val source = """
            fun b() {
                memoryDAO.markUsed(listOf(1), 0L) // stamp
            }
        """.trimIndent()

        assertTrue(SourcePin.contains(source, "memoryDAO.markUsed(listOf(1), 0L)"))
    }

    @Test
    fun `a url in a comment does not eat the next line`() {
        val source = """
            // see https://example.com/docs for the protocol
            memoryDAO.markUsed(listOf(2), 1L)
        """.trimIndent()

        assertTrue(
            "a naive line-comment strip would swallow the rest of the URL line only - code after it must survive",
            SourcePin.contains(source, "memoryDAO.markUsed(listOf(2), 1L)"),
        )
    }

    @Test
    fun `string literals survive the strip`() {
        val source = """
            val url = "https://example.com/a//b"
            val pattern = "a/*b"
        """.trimIndent()

        assertTrue(SourcePin.contains(source, "https://example.com/a//b"))
        assertTrue(SourcePin.contains(source, "a/*b"))
    }

    @Test
    fun `a char literal quote does not start a string`() {
        val source = """
            fun c(ch: Char) = ch == '"'
            memoryDAO.markUsed(emptyList(), 2L)
        """.trimIndent()

        assertTrue(
            "an unterminated string state would strip the rest of the file",
            SourcePin.contains(source, "memoryDAO.markUsed(emptyList(), 2L)"),
        )
    }
}
