package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.style.TextDecoration
import org.junit.Assert.assertEquals
import org.junit.Test

/** The regenerate diff reads as one sentence, the changed words marked in place, not as stacked fragments. */
class DiffTextTest {

    private val removed = SpanStyle(color = Color.Red, textDecoration = TextDecoration.LineThrough)
    private val added = SpanStyle(color = Color.Blue, textDecoration = TextDecoration.Underline)

    @Test
    fun `a replaced word stays inside its sentence`() {
        val text = diffAnnotatedString(wordDiff("The quick brown fox", "The quick red fox"), removed, added)

        assertEquals("The quick brown red fox", text.text)
        val spans = text.spanStyles.map { text.text.substring(it.start, it.end) to it.item }
        assertEquals(listOf("brown" to removed, "red" to added), spans)
    }

    @Test
    fun `unchanged text carries no marks`() {
        val text = diffAnnotatedString(wordDiff("same words", "same words"), removed, added)

        assertEquals("same words", text.text)
        assertEquals(0, text.spanStyles.size)
    }

    @Test
    fun `line breaks inside a run are kept`() {
        val text = diffAnnotatedString(wordDiff("one\ntwo three", "one\ntwo four"), removed, added)

        assertEquals("one\ntwo three four", text.text)
    }
}
