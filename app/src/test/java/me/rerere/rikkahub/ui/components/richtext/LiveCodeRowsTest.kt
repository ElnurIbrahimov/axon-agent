package me.rerere.rikkahub.ui.components.richtext

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** B3 - a code block being written grows, it never swaps its first lines for its last and back. */
class LiveCodeRowsTest {

    private val foldLimit = codeFoldLimit(autoCollapse = false)

    @Test
    fun `while streaming the shown rows never shrink and always end at the newest line`() {
        var previous: CodeRows? = null
        for (lines in 1..80) {
            val rows = liveCodeRows(lineCount = lines, streaming = true, foldLimit = foldLimit)
            assertTrue("$lines lines: live view shows the newest end", rows.atEnd)
            assertEquals("$lines lines: the drawn window ends at the newest line", lines, rows.first + rows.drawn)
            assertTrue("$lines lines: the window covers the rows shown", rows.drawn >= rows.visible)
            assertTrue("$lines lines: at most a few spare lines are drawn", rows.drawn - rows.visible <= LIVE_CODE_SLACK)
            assertTrue("$lines lines: never more than the live rows", rows.visible <= LIVE_CODE_ROWS)
            previous?.let { before ->
                assertTrue("$lines lines: rows never shrink", rows.visible >= before.visible)
                assertTrue("$lines lines: never jumps back toward the start", rows.first >= before.first)
            }
            previous = rows
        }
    }

    @Test
    fun `it grows a row per line up to the live rows, then holds`() {
        assertEquals(1, liveCodeRows(lineCount = 1, streaming = true, foldLimit = foldLimit).visible)
        assertEquals(LIVE_CODE_ROWS, liveCodeRows(lineCount = LIVE_CODE_ROWS, streaming = true, foldLimit = foldLimit).visible)
        assertEquals(LIVE_CODE_ROWS, liveCodeRows(lineCount = 300, streaming = true, foldLimit = foldLimit).visible)
        // An empty block still being opened takes one row.
        assertEquals(1, liveCodeRows(lineCount = 0, streaming = true, foldLimit = foldLimit).visible)
    }

    @Test
    fun `once the reply ends the block shows its first lines, folded past the limit`() {
        val folded = liveCodeRows(lineCount = 80, streaming = false, foldLimit = foldLimit)
        assertFalse(folded.atEnd)
        assertEquals(0, folded.first)
        assertEquals(foldLimit, folded.visible)

        val expanded = liveCodeRows(lineCount = 80, streaming = false, foldLimit = foldLimit, expanded = true)
        assertEquals(80, expanded.visible)
        assertEquals(80, expanded.drawn)

        val short = liveCodeRows(lineCount = 6, streaming = false, foldLimit = foldLimit)
        assertEquals(CodeRows(first = 0, drawn = 6, visible = 6, atEnd = false), short)
    }

    @Test
    fun `the line being typed counts, an empty next line does not`() {
        assertEquals(listOf("a", "b"), liveCodeLines("a\nb\n"))
        assertEquals(listOf("a", "b"), liveCodeLines("a\nb"))
        assertEquals(listOf(""), liveCodeLines(""))
    }
}
