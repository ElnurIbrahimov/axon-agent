package me.rerere.rikkahub.data.repository

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * audit/2026-10-29 4.2 - a paraphrase merge must not truncate the fact it merged into.
 *
 * `mergeIfParaphrase` used to build `(stored + " " + content).take(EXTRACTION_MAX_CHARS * 2)`,
 * i.e. 800 characters, while a stored memory may legitimately hold 2,000. A 1,200-character
 * memory was rewritten to its first 800 characters the first time a short paraphrase arrived:
 * the tail of the stored fact AND the appended nuance were both lost, contradicting the comment
 * on that branch.
 */
class MemoryMergeCapTest {

    @Test
    fun `a short merge keeps the whole stored fact`() {
        val stored = "a".repeat(1_200)
        val merged = mergeWithinCap(stored, "and after 6pm")

        assertEquals(1_200 + 1 + "and after 6pm".length, merged.length)
        assertTrue("the tail must survive", merged.endsWith("and after 6pm"))
        assertTrue("the stored text must survive intact", merged.startsWith(stored))
    }

    @Test
    fun `a merge longer than the cap is cut at a word boundary, not mid-word`() {
        val stored = (1..300).joinToString(" ") { "word$it" }
        val merged = mergeWithinCap(stored, "nuance that does not fit")

        assertTrue("must respect MAX_MEMORY_CONTENT_CHARS", merged.length <= 2_000)
        assertTrue("must not end mid-word", !merged.endsWith("wor") && merged.last() != ' ')
        assertTrue("must keep the beginning of the stored fact", merged.startsWith("word1 word2"))
    }

    @Test
    fun `a tiny merge is byte-identical to the concatenation`() {
        assertEquals("likes tea and honey", mergeWithinCap("likes tea", " and honey "))
    }

    @Test
    fun `the cap is the memory cap, not twice the extraction budget`() {
        // The regression in one line: 800 < 2,000, so a 900-character stored fact used to be cut.
        val stored = "b".repeat(900)
        assertEquals(900, mergeWithinCap(stored, "").length)
    }
}
