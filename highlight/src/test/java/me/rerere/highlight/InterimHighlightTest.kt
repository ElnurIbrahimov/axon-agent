package me.rerere.highlight

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** While a growing code block is being coloured, the colours already worked out stay on screen. */
class InterimHighlightTest {

    private val coloured = buildAnnotatedString {
        withStyle(SpanStyle(color = Color.Red)) { append("val") }
        append(" a = 1")
    }

    @Test
    fun `code that only grew keeps its colours and shows the new part plain`() {
        val shown = interimHighlight("val a = 1\nval b", "val a = 1" to coloured)
        assertEquals("val a = 1\nval b", shown.text)
        assertTrue(shown.spanStyles.any { it.item.color == Color.Red && it.start == 0 && it.end == 3 })
    }

    @Test
    fun `code that changed elsewhere starts plain`() {
        val shown = interimHighlight("var a = 2", "val a = 1" to coloured)
        assertEquals("var a = 2", shown.text)
        assertTrue(shown.spanStyles.isEmpty())
    }

    @Test
    fun `with nothing coloured yet the code shows plain`() {
        assertEquals("val a", interimHighlight("val a", null).text)
    }
}
