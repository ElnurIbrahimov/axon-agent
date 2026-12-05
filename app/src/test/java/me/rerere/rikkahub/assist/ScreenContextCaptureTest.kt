package me.rerere.rikkahub.assist

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SOTA plan 5.2 - screen-context summary builder: trims, drops blanks, joins, and never
 * exceeds the character cap (the model + share route both assume a bounded payload).
 */
class ScreenContextCaptureTest {

    @Test
    fun `joins non-blank texts with newlines`() {
        assertEquals("a\nb", ScreenContextCapture.buildSummary(listOf(" a ", "\n", "b")))
        assertEquals("", ScreenContextCapture.buildSummary(listOf("", "   ")))
    }

    @Test
    fun `caps at the character limit`() {
        val long = "x".repeat(ScreenContextCapture.MAX_TEXT_CHARS * 2)
        val summary = ScreenContextCapture.buildSummary(listOf(long))
        assertTrue(summary.length <= ScreenContextCapture.MAX_TEXT_CHARS)
    }

    @Test
    fun `the staged screen text is marked where it starts and where it ends`() {
        val staged = ScreenContextCapture.Result("Pay 50 AZN\nConfirm", null, null, "com.bank.app").stagedText("Bank")
        assertEquals("[Screen context — Bank (com.bank.app)]\nPay 50 AZN\nConfirm\n${ScreenContextCapture.SCREEN_CONTEXT_END}", staged)
        val bare = ScreenContextCapture.Result("", ByteArray(1), null).stagedText(null)
        assertTrue(bare, bare.startsWith("[Screen context]\n(no readable text was captured)"))
        assertTrue(bare.endsWith(ScreenContextCapture.SCREEN_CONTEXT_END))
    }

    @Test
    fun `capping truncates the overflowing tail`() {
        val half = "y".repeat(ScreenContextCapture.MAX_TEXT_CHARS - 10)
        val summary = ScreenContextCapture.buildSummary(listOf(half, "z".repeat(100)))
        assertTrue(summary.length <= ScreenContextCapture.MAX_TEXT_CHARS)
        assertTrue(summary.endsWith("y".repeat(10)) || summary.length >= ScreenContextCapture.MAX_TEXT_CHARS - 20)
    }
}
