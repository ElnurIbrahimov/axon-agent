package me.rerere.ai.provider.providers.openai

import me.rerere.ai.core.ReasoningLevel
import org.junit.Assert.assertEquals
import org.junit.Test

/** dig 06 F-03 - the chat-completions effort clamp: xhigh/max -> high, none -> low. */
class ChatEffortClampTest {

    @Test
    fun `openai surface clamps xhigh and max to high`() {
        assertEquals("high", openAiChatEffort(ReasoningLevel.XHIGH))
        assertEquals("high", openAiChatEffort(ReasoningLevel.MAX))
        assertEquals("high", openAiChatEffort(ReasoningLevel.HIGH))
        assertEquals("medium", openAiChatEffort(ReasoningLevel.MEDIUM))
        assertEquals("low", openAiChatEffort(ReasoningLevel.LOW))
        // "none" (thinking off) is not expressible here; degrade to low, never send "none".
        assertEquals("low", openAiChatEffort(ReasoningLevel.OFF))
    }

    @Test
    fun `opencode gateway clamps the same way`() {
        assertEquals("high", openCodeChatEffort(ReasoningLevel.XHIGH))
        assertEquals("high", openCodeChatEffort(ReasoningLevel.MAX))
        assertEquals("medium", openCodeChatEffort(ReasoningLevel.MEDIUM))
    }
}
