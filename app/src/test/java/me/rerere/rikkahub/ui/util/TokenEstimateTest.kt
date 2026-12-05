package me.rerere.rikkahub.ui.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-10-22 ten-lens L07-P3 - the streaming readout divided characters by 4, which is the
 * English-prose heuristic. This app is Chinese-first, so the number was low by 3-4x on the
 * language most of its users read.
 */
class TokenEstimateTest {

    @Test
    fun `latin prose stays near the four-chars-per-token heuristic`() {
        val text = "The quick brown fox jumps over the lazy dog."
        assertTrue(estimatedTokenCount(text) in 8.0..12.5)
    }

    @Test
    fun `cjk text carries far more tokens than characters-over-four`() {
        val text = "这是一个中文句子用于测试"
        val cjk = estimatedTokenCount(text)
        val naive = text.length / 4.0
        assertTrue("cjk=$cjk must exceed the naive estimate $naive", cjk > naive * 2)
        assertEquals(text.length * 0.8, cjk, 0.001)
    }

    @Test
    fun `mixed text is counted per script`() {
        // 4 CJK chars at 0.8 + "Kotlin" (6 latin) at 0.25; the two spaces carry nothing.
        assertEquals(4 * 0.8 + 6 * 0.25, estimatedTokenCount("使用 Kotlin 写作"), 0.001)
    }

    @Test
    fun `an empty string is zero`() {
        assertEquals(0.0, estimatedTokenCount(""), 0.0)
    }

    @Test
    fun `whitespace and newlines do not inflate the count`() {
        assertEquals(estimatedTokenCount("abc"), estimatedTokenCount("a b\nc"), 0.001)
    }
}
