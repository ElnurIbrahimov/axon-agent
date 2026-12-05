package me.rerere.rikkahub.data.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * audit-2026-10-23 3.2 - the tool-output cap was a Kotlin Char count, so the same "32K" meant ~8K
 * tokens of English and ~32K tokens of Chinese (≈1 token per CJK char). Four tools in one batch
 * could put ~131K chars into a single request regardless of the model's window. The cap is now
 * UTF-8 bytes, and the in-band marker reports bytes omitted.
 */
class ToolOutputByteCapTest {

    @Test
    fun `ascii costs one byte per char`() {
        assertEquals(5, utf8Length("hello"))
    }

    @Test
    fun `cyrillic costs two bytes per char`() {
        assertEquals(12, utf8Length("привет"))
    }

    @Test
    fun `cjk costs three bytes per char`() {
        assertEquals(9, utf8Length("中文测"))
    }

    @Test
    fun `a surrogate pair costs four bytes, not six`() {
        val emoji = "😀" // U+1F600, one code point, two chars
        assertEquals(2, emoji.length)
        assertEquals(4, utf8Length(emoji))
    }

    @Test
    fun `text under the cap is returned unchanged`() {
        val text = "中文".repeat(100)
        assertEquals(text, truncateToolOutputInBand(text, maxBytes = 1_000))
    }

    @Test
    fun `cjk text is cut at the byte budget, not the char budget`() {
        // 2,000 CJK chars = 6,000 bytes. A 3,000-byte budget must keep roughly half of them.
        val text = "中".repeat(2_000)
        val truncated = truncateToolOutputInBand(text, maxBytes = 3_000)
        assertTrue("result must fit the byte budget (plus the marker)", utf8Length(truncated) < 3_500)
        assertTrue("marker states the omitted bytes", truncated.contains("bytes omitted (UTF-8)"))
    }

    @Test
    fun `ascii text of the same char count is NOT truncated`() {
        // The regression this pins: 2,000 ASCII chars is 2,000 bytes, well under a 3,000 budget.
        val text = "a".repeat(2_000)
        assertEquals(text, truncateToolOutputInBand(text, maxBytes = 3_000))
    }

    @Test
    fun `a cut never splits a surrogate pair`() {
        val text = "a" + "😀".repeat(500)
        val truncated = truncateToolOutputInBand(text, maxBytes = 100)
        assertTrue("result must not contain an unpaired surrogate", !hasLoneSurrogate(truncated))
    }

    /** Walks the string once; true when a high surrogate is not followed by its low half (or vice versa). */
    private fun hasLoneSurrogate(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            when {
                Character.isHighSurrogate(ch) -> {
                    if (i + 1 >= text.length || !Character.isLowSurrogate(text[i + 1])) return true
                    i += 2
                }
                Character.isLowSurrogate(ch) -> return true
                else -> i++
            }
        }
        return false
    }
}
