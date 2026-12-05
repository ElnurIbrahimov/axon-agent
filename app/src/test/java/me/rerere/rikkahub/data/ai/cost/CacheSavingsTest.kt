package me.rerere.rikkahub.data.ai.cost

import me.rerere.ai.provider.Model
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Wire-up round - cache savings: cached tokens priced at the full input rate minus the
 * cache-read rate; null whenever a price is unknown (never fabricated), zero-clamped.
 */
class CacheSavingsTest {

    private fun model(prompt: Double?, cached: Double?): Model = Model(
        modelId = "m",
        pricePromptPerToken = prompt,
        priceCachedPromptPerToken = cached,
    )

    @Test
    fun `savings use the delta between full and cache read price`() {
        val savings = CostEngine.cacheSavingsUsd(
            CostTokens(cachedTokens = 1_000),
            model(prompt = 1e-6, cached = 1e-7),
        )
        assertEquals(1000 * (1e-6 - 1e-7), savings!!, 1e-12)
    }

    @Test
    fun `null whenever a price or the model is unknown`() {
        assertNull(CostEngine.cacheSavingsUsd(CostTokens(cachedTokens = 5), model(prompt = null, cached = 1e-7)))
        assertNull(CostEngine.cacheSavingsUsd(CostTokens(cachedTokens = 5), model(prompt = 1e-6, cached = null)))
        assertNull(CostEngine.cacheSavingsUsd(CostTokens(cachedTokens = 5), null))
    }

    @Test
    fun `no cached tokens means no savings line`() {
        assertNull(CostEngine.cacheSavingsUsd(CostTokens(cachedTokens = 0), model(1e-6, 1e-7)))
    }

    @Test
    fun `negative delta clamps to zero`() {
        val savings = CostEngine.cacheSavingsUsd(
            CostTokens(cachedTokens = 1_000),
            model(prompt = 1e-7, cached = 1e-6),
        )
        assertEquals(0.0, savings!!, 0.0)
    }
}
