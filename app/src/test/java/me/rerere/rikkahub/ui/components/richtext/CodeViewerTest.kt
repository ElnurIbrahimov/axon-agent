package me.rerere.rikkahub.ui.components.richtext

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The full-screen code viewer finds lines; a block still being written shows its tail. */
class CodeViewerTest {

    @Test
    fun `search finds every line with the words, any case`() {
        val lines = listOf("fun main() {", "    println(\"Hi\")", "    PRINTLN(x)", "}")
        assertEquals(listOf(1, 2), codeSearchMatches(lines, "println"))
        assertTrue(codeSearchMatches(lines, "  ").isEmpty())
        assertTrue(codeSearchMatches(lines, "absent").isEmpty())
    }

    @Test
    fun `a block being written shows its newest lines and counts the written ones`() {
        val lines = (1..30).map { "line $it" } + ""
        val (tail, count) = liveCodeTail(lines, tail = 3)
        assertEquals(listOf("line 28", "line 29", "line 30"), tail)
        assertEquals(30, count)
    }

    @Test
    fun `a saved block is named for its language`() {
        assertTrue(codeFileName("Python").endsWith(".py"))
        assertTrue(codeFileName("unknown").endsWith(".txt"))
    }
}
