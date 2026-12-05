package me.rerere.rikkahub.ui.components.richtext

import androidx.compose.ui.Alignment
import me.rerere.rikkahub.ui.components.table.shouldFreezeFirstColumn
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The full-screen table sorts by a tapped column; a reply's table freezes its labels when it scrolls. */
class TableSortTest {

    private val rows = listOf(
        listOf("DeepSeek", "\$0.27", "1M"),
        listOf("claude", "\$3.00", "200k"),
        listOf("Gemini", "", "2M"),
        listOf("Grok", "−\$1.50", "n/a"),
        listOf("**Bold**", "\$0.27", "128k"),
    )

    private fun names(sorted: List<List<String>>) = sorted.map { it[0] }

    @Test
    fun `a tap cycles ascending, descending, then back to as written`() {
        val first = nextTableSort(null, 1)
        assertEquals(TableSort(1, TableSortDirection.Ascending), first)
        val second = nextTableSort(first, 1)
        assertEquals(TableSort(1, TableSortDirection.Descending), second)
        assertNull(nextTableSort(second, 1))
        // Another column starts ascending.
        assertEquals(TableSort(2, TableSortDirection.Ascending), nextTableSort(second, 2))
    }

    @Test
    fun `no sort keeps the rows as written`() {
        assertEquals(rows, sortTableRows(rows, null, numeric = false))
    }

    @Test
    fun `a number column sorts by value, blanks and words last, ties as written`() {
        val up = sortTableRows(rows, TableSort(1, TableSortDirection.Ascending), numeric = true)
        assertEquals(listOf("Grok", "DeepSeek", "**Bold**", "claude", "Gemini"), names(up))
        val down = sortTableRows(rows, TableSort(1, TableSortDirection.Descending), numeric = true)
        assertEquals(listOf("claude", "DeepSeek", "**Bold**", "Grok", "Gemini"), names(down))
    }

    @Test
    fun `a text column sorts ignoring case and markdown marks`() {
        val up = sortTableRows(rows, TableSort(0, TableSortDirection.Ascending), numeric = false)
        assertEquals(listOf("**Bold**", "claude", "DeepSeek", "Gemini", "Grok"), names(up))
    }

    @Test
    fun `number cells read their sign, currency, separators and suffixes`() {
        assertEquals(0.27, tableSortNumber("\$0.27")!!, 1e-9)
        assertEquals(-1.5, tableSortNumber("−\$1.50")!!, 1e-9)
        assertEquals(-1.5, tableSortNumber("\$-1.50")!!, 1e-9)
        assertEquals(1234.0, tableSortNumber("1,234")!!, 1e-9)
        assertEquals(12.0, tableSortNumber("12%")!!, 1e-9)
        assertEquals(200_000.0, tableSortNumber("200k")!!, 1e-9)
        assertEquals(2_000_000.0, tableSortNumber("**2M**")!!, 1e-9)
        assertNull(tableSortNumber("n/a"))
        assertNull(tableSortNumber(""))
    }

    @Test
    fun `number columns sit at the end of their cells`() {
        assertEquals(listOf(Alignment.CenterStart, Alignment.CenterEnd), tableColumnAlignments(listOf(false, true)))
    }

    @Test
    fun `the first column freezes only when the table scrolls and the labels leave room`() {
        // 4 columns, 600px wide in a 400px box, labels 120px: freeze.
        assertTrue(shouldFreezeFirstColumn(columnCount = 4, firstWidth = 120, naturalWidth = 600, viewportWidth = 400))
        // The table fits: nothing scrolls under anything.
        assertFalse(shouldFreezeFirstColumn(columnCount = 4, firstWidth = 120, naturalWidth = 380, viewportWidth = 400))
        // Wide labels would leave too little for the rest.
        assertFalse(shouldFreezeFirstColumn(columnCount = 4, firstWidth = 220, naturalWidth = 900, viewportWidth = 400))
        // One column has nothing to scroll past it.
        assertFalse(shouldFreezeFirstColumn(columnCount = 1, firstWidth = 100, naturalWidth = 900, viewportWidth = 400))
    }
}
