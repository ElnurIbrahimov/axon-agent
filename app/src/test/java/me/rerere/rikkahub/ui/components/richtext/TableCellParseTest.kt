package me.rerere.rikkahub.ui.components.richtext

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * A table's cells were each a full MarkdownBlock: a parse in composition, a parse coroutine and a
 * second parse off the main thread, per cell, and again for every cell as a streaming table grew.
 * The table now parses its cells once, and a growing table parses only the cell that changed.
 */
class TableCellParseTest {

    @Test
    fun `every cell is parsed once`() {
        val memo = CellParseMemo { text: String -> "parsed($text)" }
        val cells = listOf("Name", "Age", "Alice", "30", "Bob", "30")

        val parsed = memo.cells(cells)

        assertEquals(5, memo.parses) // "30" twice, parsed once
        assertEquals("parsed(Alice)", parsed.getValue("Alice"))
    }

    @Test
    fun `a streaming table parses only the cell still being written`() {
        val memo = CellParseMemo { text: String -> text.uppercase() }
        val done = listOf("Name", "Age", "Alice", "30")
        memo.cells(done + "B")
        memo.cells(done + "Bo")
        memo.cells(done + "Bob")

        assertEquals(4 + 3, memo.parses)
        assertEquals("BOB", memo.cells(done + "Bob").getValue("Bob"))
        assertEquals(4 + 3, memo.parses)
    }

    @Test
    fun `cells the table no longer shows are let go`() {
        val memo = CellParseMemo { text: String -> text }
        memo.cells(listOf("a", "b"))
        memo.cells(listOf("a"))
        memo.cells(listOf("a", "b"))
        assertEquals("b was let go, so it is parsed again", 3, memo.parses)
    }
}
