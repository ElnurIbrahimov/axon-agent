package me.rerere.ai.provider.providers.claude

import me.rerere.ai.core.TokenUsage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Ten-lens 2026-10-11 L2-F2 pin: multi-pass (pause_turn) responses sum their passes'
 * usage, and the sum must keep the cache-write premium and provider-reported cost.
 */
class ClaudeUsageSumTest {

    @Test
    fun `multi-pass sums keep cache-write tokens and cost`() {
        val first = TokenUsage(
            promptTokens = 10,
            completionTokens = 5,
            cachedTokens = 2,
            totalTokens = 15,
            cacheWriteTokens = 3,
            cost = 0.01,
        )
        val second = TokenUsage(
            promptTokens = 7,
            completionTokens = 3,
            cachedTokens = 1,
            totalTokens = 10,
            cacheWriteTokens = 4,
            cost = 0.02,
        )
        val summed = first.sum(second)!!
        assertEquals(7, summed.cacheWriteTokens)
        assertEquals(0.03, summed.cost!!, 0.0001)
    }

    @Test
    fun `null cost stays null when neither pass reports one`() {
        val summed = TokenUsage(promptTokens = 1).sum(TokenUsage(promptTokens = 2))!!
        assertNull(summed.cost)
    }
}
