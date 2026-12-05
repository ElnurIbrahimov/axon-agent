package me.rerere.rikkahub.data.ai.cost

import me.rerere.ai.provider.Model
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Cache writes cost more than plain input: the model's write price, else 1.25x input. */
class CacheWriteCostTest {

    private val tokens = CostTokens(promptTokens = 1_000, cacheWriteTokens = 400, completionTokens = 0)

    @Test
    fun `the known write price is used and the estimate is exact`() {
        val model = Model(modelId = "m", pricePromptPerToken = 1.0, priceCacheWritePerToken = 2.0)
        val estimate = CostEngine.estimate(tokens, model)!!
        assertEquals(600 * 1.0 + 400 * 2.0, estimate.usd, 1e-9)
        assertFalse(estimate.estimated)
    }

    @Test
    fun `one-hour writes cost twice the input rate`() {
        val model = Model(modelId = "m", pricePromptPerToken = 1.0, priceCacheWritePerToken = 1.25)
        val mixed = CostTokens(promptTokens = 1_000, cacheWriteTokens = 400, cacheWrite1hTokens = 300)
        val estimate = CostEngine.estimate(mixed, model)!!
        assertEquals(600 * 1.0 + 100 * 1.25 + 300 * 2.0, estimate.usd, 1e-9)
        assertFalse(estimate.estimated)
    }

    @Test
    fun `without a write price, writes cost a quarter more and are flagged`() {
        val model = Model(modelId = "m", pricePromptPerToken = 1.0)
        val estimate = CostEngine.estimate(tokens, model)!!
        assertEquals(600 * 1.0 + 400 * 1.25, estimate.usd, 1e-9)
        assertTrue(estimate.estimated)
    }
}
