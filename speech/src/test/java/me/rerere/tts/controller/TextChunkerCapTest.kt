package me.rerere.tts.controller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * deep-20 C27 (L15) - a segment without punctuation longer than the cap must be hard-split:
 * engines reject or truncate oversize utterances.
 */
class TextChunkerCapTest {

    @Test
    fun `oversized segments are hard-split at the cap`() {
        val chunker = TextChunker(maxChunkLength = 20)
        val chunks = chunker.split("a".repeat(95))
        assertTrue(chunks.isNotEmpty())
        assertTrue(
            "all chunks <= 20, got ${chunks.map { it.text.length }}",
            chunks.all { it.text.length <= 20 },
        )
        assertEquals(95, chunks.sumOf { it.text.length })
    }

    @Test
    fun `phrases grouped under the cap keep the spaces between them`() {
        val chunker = TextChunker(maxChunkLength = 50)
        val chunks = chunker.split("Hello there. Another sentence! And a third?")
        assertEquals(listOf("Hello there. Another sentence! And a third?"), chunks.map { it.text })
    }

    @Test
    fun `a space goes only where the text had whitespace`() {
        val chunker = TextChunker(maxChunkLength = 50)
        assertEquals(listOf("你好。今天天气很好！"), chunker.split("你好。今天天气很好！").map { it.text })
        assertEquals(listOf("It costs 3.5 manat, ok?"), chunker.split("It costs 3.5 manat, ok?").map { it.text })
        assertEquals(listOf("Line one, line two"), chunker.split("Line one,\nline two").map { it.text })
    }
}
