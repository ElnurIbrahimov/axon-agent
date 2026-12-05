package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.plus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 2026-10-22 ten-lens L01-4 - `merge` is replace-on-non-zero, right for a stream and wrong across
 * the steps of one turn (the assistant message is reused, so step N's numbers overwrote N-1's).
 * The turn now accumulates, and these pin the arithmetic.
 */
class UsageAccumulationTest {

    @Test
    fun `steps add up instead of replacing`() {
        val step1 = TokenUsage(promptTokens = 1_000, completionTokens = 100, totalTokens = 1_100, cost = 0.01)
        val step2 = TokenUsage(promptTokens = 2_000, completionTokens = 200, totalTokens = 2_200, cost = 0.02)

        val total = accumulateStepUsage(accumulateStepUsage(null, step1), step2)!!

        assertEquals(3_000, total.promptTokens)
        assertEquals(300, total.completionTokens)
        assertEquals(3_300, total.totalTokens)
        assertEquals(0.03, total.cost!!, 1e-9)
    }

    @Test
    fun `a step that reported nothing leaves the total alone`() {
        val step1 = TokenUsage(promptTokens = 10, totalTokens = 10)
        val silent = TokenUsage()

        val total = accumulateStepUsage(accumulateStepUsage(null, step1), silent)!!

        assertEquals(10, total.totalTokens)
    }

    @Test
    fun `an unknown cost stays unknown rather than becoming zero`() {
        val withCost = TokenUsage(totalTokens = 5, cost = 0.5)
        val withoutCost = TokenUsage(totalTokens = 7)

        val total = (withCost + withoutCost)
        assertEquals(12, total.totalTokens)
        assertEquals(0.5, total.cost!!, 1e-9)

        assertNull("both unknown -> unknown", (TokenUsage(totalTokens = 1) + TokenUsage(totalTokens = 2)).cost)
    }

    @Test
    fun `a turn with no usage at all stays null`() {
        assertNull(accumulateStepUsage(null, null))
        assertNull(accumulateStepUsage(null, TokenUsage()))
    }
}
