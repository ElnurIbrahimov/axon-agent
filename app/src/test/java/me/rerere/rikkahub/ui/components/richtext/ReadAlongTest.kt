package me.rerere.rikkahub.ui.components.richtext

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import me.rerere.tts.controller.TextChunker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Read-along: the sentence being spoken is found in the message and drawn highlighted. */
class ReadAlongTest {

    @Test
    fun `a spoken piece is found even though the reader drops the spaces between phrases`() {
        val text = "Hello, world. How are you?"
        assertEquals(0 until 13, spokenRange(text, "Hello,world."))
        assertEquals(14 until text.length, spokenRange(text, "How are you?"))
    }

    @Test
    fun `every piece the real chunker makes maps back onto the paragraph, in order`() {
        val paragraph = "The plan has three parts. First, we measure the phone. Then we change the list, " +
            "the code blocks and the tables; finally we measure again and compare the numbers."
        val chunks = TextChunker(maxChunkLength = 40).split(paragraph)
        assertTrue(chunks.size > 2)
        var last = -1
        chunks.forEach { chunk ->
            val range = spokenRange(paragraph, chunk.text)
            assertTrue("not found: ${chunk.text}", range != null)
            assertTrue(range!!.first > last)
            last = range.first
        }
    }

    @Test
    fun `a spoken piece longer than this paragraph lights the whole paragraph`() {
        assertEquals(0 until 10, spokenRange("First item", "First item\nSecond item"))
    }

    @Test
    fun `a piece from elsewhere lights nothing here`() {
        assertNull(spokenRange("Something else entirely", "Hello,world."))
        assertNull(spokenRange("", "Hello"))
    }

    @Test
    fun `the spoken range is drawn highlighted`() {
        val marked = highlightSpoken(AnnotatedString("Hello, world. How are you?"), "How are you?", Color.Yellow)
        val span = marked.spanStyles.single { it.item.background == Color.Yellow }
        assertEquals(14 to 26, span.start to span.end)
    }
}
