package me.rerere.ai.provider.providers.openai

import me.rerere.ai.core.ReasoningLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Ten-lens 2026-10-13 (L02-03) - the Responses builder must clamp the effort enum for xAI
 * hosts (which top out at "high" and reject "none"), while every other host keeps the raw
 * values (OpenAI/Codex accept "none").
 */
class ResponseApiEffortClampTest {

    @Test
    fun `xai hosts clamp xhigh and max to high and omit none`() {
        assertEquals("high", resolveResponseEffort(ReasoningLevel.XHIGH, "api.x.ai"))
        assertEquals("high", resolveResponseEffort(ReasoningLevel.MAX, "api.x.ai"))
        assertNull(resolveResponseEffort(ReasoningLevel.OFF, "api.x.ai"))
        assertNull(resolveResponseEffort(ReasoningLevel.AUTO, "api.x.ai"))
        assertEquals("low", resolveResponseEffort(ReasoningLevel.LOW, "api.x.ai"))
        assertEquals("medium", resolveResponseEffort(ReasoningLevel.MEDIUM, "api.x.ai"))
        assertEquals("high", resolveResponseEffort(ReasoningLevel.HIGH, "api.x.ai"))
    }

    @Test
    fun `other hosts keep the raw effort values`() {
        assertEquals("none", resolveResponseEffort(ReasoningLevel.OFF, "api.openai.com"))
        assertEquals("xhigh", resolveResponseEffort(ReasoningLevel.XHIGH, "api.openai.com"))
        assertEquals("max", resolveResponseEffort(ReasoningLevel.MAX, "chatgpt.com"))
        assertNull(resolveResponseEffort(ReasoningLevel.AUTO, "api.openai.com"))
    }
}
