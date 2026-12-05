package me.rerere.ai.provider.providers.google

import me.rerere.ai.core.ReasoningLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Each Gemini model gets only a thinking level it accepts (Gemini thinking docs, 2026-11). */
class GeminiThinkingLevelTest {

    @Test
    fun `levels per model family`() {
        assertEquals(listOf("low", "high"), geminiThinkingLevels("gemini-3-pro-preview"))
        assertEquals(listOf("low", "medium", "high"), geminiThinkingLevels("models/gemini-3.1-pro-preview"))
        assertEquals(listOf("minimal", "low", "medium", "high"), geminiThinkingLevels("gemini-3-flash-preview"))
        assertEquals(listOf("low", "medium", "high"), geminiThinkingLevels("gemini-3.8-flash"))
        assertEquals(listOf("low", "medium", "high"), geminiThinkingLevels("gemini-4-carbon"))
        assertEquals(listOf("low", "medium", "high", "xhigh"), geminiThinkingLevels("gemini-4-hydrogen"))
        // Neon lists xhigh too; Carbon and Argon do not.
        assertEquals(listOf("low", "medium", "high", "xhigh"), geminiThinkingLevels("gemini-4-neon"))
        assertEquals(listOf("low", "medium", "high"), geminiThinkingLevels("gemini-4-argon"))
    }

    @Test
    fun `older, image and alias ids keep the thinking budget`() {
        assertNull(geminiThinkingLevels("gemini-2.5-pro"))
        assertNull(geminiThinkingLevels("gemini-3-pro-image-preview"))
        assertNull(geminiThinkingLevels("gemini-flash-latest"))
    }

    @Test
    fun `a level the model lacks steps down to one it has`() {
        val threePro = geminiThinkingLevels("gemini-3-pro-preview")!!
        assertEquals("low", geminiThinkingLevelFor(ReasoningLevel.MEDIUM, threePro))
        assertEquals("low", geminiThinkingLevelFor(ReasoningLevel.OFF, threePro))
        assertEquals("high", geminiThinkingLevelFor(ReasoningLevel.MAX, threePro))
        val flash = geminiThinkingLevels("gemini-3-flash-preview")!!
        assertEquals("minimal", geminiThinkingLevelFor(ReasoningLevel.OFF, flash))
        val hydrogen = geminiThinkingLevels("gemini-4-hydrogen")!!
        assertEquals("xhigh", geminiThinkingLevelFor(ReasoningLevel.XHIGH, hydrogen))
        assertEquals("low", geminiThinkingLevelFor(ReasoningLevel.OFF, hydrogen))
    }
}
