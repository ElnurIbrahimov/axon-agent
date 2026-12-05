package me.rerere.rikkahub.ui.components.richtext

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/** Freshly revealed text fades in by age; older text is left alone. */
class StreamTailTest {

    @Test
    fun `alpha grows with age and is full once the fade is over`() {
        assertEquals(0.3f, StreamTail.alphaForAge(0), 1e-4f)
        assertEquals(0.65f, StreamTail.alphaForAge(140), 1e-4f)
        assertEquals(1f, StreamTail.alphaForAge(280), 0f)
        assertEquals(1f, StreamTail.alphaForAge(5_000), 0f)
    }

    @Test
    fun `each fresh step of the text is dimmed by its own age`() {
        val text = AnnotatedString("a".repeat(30))
        val tail = StreamTail(listOf(RevealMark(10, 0), RevealMark(20, 140)), nowMs = 140, length = 30)

        val spans = fadeTail(text, charsAfter = 0, tail = tail, color = Color.White).spanStyles

        assertEquals(2, spans.size)
        assertEquals(10 to 20, spans[0].start to spans[0].end)
        assertEquals(0.65f, spans[0].item.color.alpha, 0.01f)
        assertEquals(20 to 30, spans[1].start to spans[1].end)
        assertEquals(0.3f, spans[1].item.color.alpha, 0.01f)
    }

    @Test
    fun `a paragraph that ends before the fresh text is returned untouched`() {
        val text = AnnotatedString("old paragraph")
        val tail = StreamTail(listOf(RevealMark(40, 0)), nowMs = 0, length = 60)

        assertSame(text, fadeTail(text, charsAfter = 30, tail = tail, color = Color.White))
    }
}
