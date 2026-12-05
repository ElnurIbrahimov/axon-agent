package me.rerere.rikkahub.data.ai.cost

import me.rerere.ai.provider.Model
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CostEngineTest {

    private fun pricedModel(
        input: Double? = 1e-6,
        output: Double? = 2e-6,
        cachedRead: Double? = 1e-7,
    ) = Model(
        modelId = "m",
        pricePromptPerToken = input,
        priceCompletionPerToken = output,
        priceCachedPromptPerToken = cachedRead,
    )

    @Test
    fun `cache-aware math splits cached from fresh input`() {
        val estimate = CostEngine.estimate(
            CostTokens(promptTokens = 1_000, completionTokens = 500, cachedTokens = 800),
            pricedModel(),
        )!!
        // 200 fresh * 1e-6 + 800 cached * 1e-7 + 500 out * 2e-6
        assertEquals(200 * 1e-6 + 800 * 1e-7 + 500 * 2e-6, estimate.usd, 1e-12)
        assertTrue(!estimate.estimated)
    }

    @Test
    fun `provider-reported cost always wins and is exact`() {
        val estimate = CostEngine.estimate(
            CostTokens(promptTokens = 1_000, completionTokens = 500, providerReportedCostUsd = 0.042),
            pricedModel(),
        )!!
        assertEquals(0.042, estimate.usd, 1e-12)
        assertTrue(!estimate.estimated)
    }

    @Test
    fun `cached tokens fall back to the input price and flag the estimate`() {
        val estimate = CostEngine.estimate(
            CostTokens(promptTokens = 100, cachedTokens = 100),
            pricedModel(cachedRead = null),
        )!!
        assertEquals(100 * 1e-6, estimate.usd, 1e-12)
        assertTrue(estimate.estimated)
    }

    @Test
    fun `cache-write tokens flag the estimate as inexact`() {
        // deep-10 02-F5 - the provider bills cache writes ABOVE the input rate and no write
        // price is modelled: the write portion rides the input rate but the estimate is
        // flagged instead of reporting an exact-looking number.
        val estimate = CostEngine.estimate(
            CostTokens(promptTokens = 1_000, cachedTokens = 100, cacheWriteTokens = 300),
            pricedModel(),
        )!!
        assertTrue(estimate.estimated)
    }

    @Test
    fun `unpriceable components return null instead of guessing`() {
        assertNull(CostEngine.estimate(CostTokens(promptTokens = 100), null))
        assertNull(CostEngine.estimate(CostTokens(promptTokens = 100), pricedModel(input = null)))
        assertNull(CostEngine.estimate(CostTokens(completionTokens = 10), pricedModel(output = null)))
        assertNull(
            CostEngine.estimate(CostTokens(promptTokens = 100, cachedTokens = 100), pricedModel(input = null, cachedRead = null)),
        )
    }

    @Test
    fun `zero tokens cost zero`() {
        val estimate = CostEngine.estimate(CostTokens(), pricedModel())!!
        assertEquals(0.0, estimate.usd, 1e-12)
    }

    @Test
    fun `cached never exceeds prompt`() {
        val estimate = CostEngine.estimate(
            CostTokens(promptTokens = 50, cachedTokens = 500),
            pricedModel(),
        )!!
        // clamped: 0 fresh + 50 cached + 0 out
        assertEquals(50 * 1e-7, estimate.usd, 1e-12)
    }

    @Test
    fun `formatUsd labels stay compact`() {
        assertEquals("$0", CostEngine.formatUsd(0.0))
        assertEquals("<$0.01", CostEngine.formatUsd(0.004))
        assertEquals("$0.03", CostEngine.formatUsd(0.031))
        assertEquals("$4", CostEngine.formatUsd(4.0))
        assertEquals("$123", CostEngine.formatUsd(123.4))
    }
}
