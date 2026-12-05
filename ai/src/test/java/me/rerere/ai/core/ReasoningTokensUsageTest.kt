package me.rerere.ai.core

import org.junit.Assert.assertEquals
import org.junit.Test

/** Thinking tokens add up across a turn's steps and survive a stream's usage updates. */
class ReasoningTokensUsageTest {

    @Test
    fun `steps add their thinking tokens`() {
        val total = TokenUsage(completionTokens = 100, reasoningTokens = 60) +
            TokenUsage(completionTokens = 50, reasoningTokens = 20)
        assertEquals(80, total.reasoningTokens)
    }

    @Test
    fun `a later usage report without the field keeps the earlier count`() {
        val merged = TokenUsage(completionTokens = 100, reasoningTokens = 60)
            .merge(TokenUsage(completionTokens = 120))
        assertEquals(60, merged.reasoningTokens)
        assertEquals(90, (null as TokenUsage?).merge(TokenUsage(reasoningTokens = 90)).reasoningTokens)
    }
}
