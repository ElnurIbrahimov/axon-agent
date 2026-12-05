package me.rerere.ai.provider.providers.openai

import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.openAiPromptCacheKey
import me.rerere.ai.util.xaiPromptCacheKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** OpenAI gets the chosen effort; a model that rejects it gets the nearest lower one. */
class OpenAiEffortFallbackTest {

    private val rejected = HttpException(
        "Unsupported value: 'reasoning_effort' does not support 'none' with this model.",
        400,
    )

    @Test
    fun `a rejected effort steps down`() {
        assertEquals(ReasoningLevel.LOW, openAiEffortFallback(ReasoningLevel.OFF, rejected))
        assertEquals(ReasoningLevel.XHIGH, openAiEffortFallback(ReasoningLevel.MAX, rejected))
        assertEquals(ReasoningLevel.HIGH, openAiEffortFallback(ReasoningLevel.XHIGH, java.io.IOException("wrapped", rejected)))
    }

    @Test
    fun `other failures and plain levels are not retried`() {
        assertNull(openAiEffortFallback(ReasoningLevel.HIGH, rejected))
        assertNull(openAiEffortFallback(ReasoningLevel.MAX, HttpException("context too long", 400)))
        assertNull(openAiEffortFallback(ReasoningLevel.MAX, HttpException("reasoning_effort overloaded", 503)))
    }

    @Test
    fun `the cache key goes only to openai and xai, hashed`() {
        val key = openAiPromptCacheKey("api.openai.com", "conv-1")
        assertNotNull(key)
        assertEquals(64, key!!.length)
        assertNull(openAiPromptCacheKey("api.deepseek.com", "conv-1"))
        // The Codex backend caches per prompt_cache_key too; each step used to miss it.
        assertEquals(key, openAiPromptCacheKey("chatgpt.com", "conv-1"))
        assertNull(openAiPromptCacheKey("api.openai.com", null))
        assertNull(xaiPromptCacheKey("api.openai.com", "conv-1"))
    }
}
