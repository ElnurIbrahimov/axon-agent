package me.rerere.rikkahub.data.ai.cost

import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import java.time.Instant

/**
 * DeepSeek's own API bills 01:00-04:00 and 06:00-10:00 UTC on weekdays at twice the off-peak
 * rate that models.dev lists; the cost used to ignore the hour, so a peak turn showed half its
 * price and the budget caps fired late.
 */
class DeepSeekPeakPricingTest {

    private val deepSeek = ProviderSetting.OpenAI(baseUrl = "https://api.deepseek.com")
    private val flash = Model(
        modelId = "deepseek-flash",
        pricePromptPerToken = 0.15 / 1_000_000,
        priceCompletionPerToken = 0.6 / 1_000_000,
        priceCachedPromptPerToken = 0.003 / 1_000_000,
    )
    private val usage = TokenUsage(promptTokens = 1_000_000, completionTokens = 1_000_000, cachedTokens = 0)

    // 2026-11-23 is a Monday.
    private val mondayPeak = Instant.parse("2026-11-23T07:30:00Z")
    private val mondayOffPeak = Instant.parse("2026-11-23T05:00:00Z")
    private val saturdayPeakHour = Instant.parse("2026-11-21T07:30:00Z")

    @Test
    fun `the peak windows are weekday UTC hours`() {
        assertEquals(2.0, CostEngine.deepSeekPeakMultiplier(Instant.parse("2026-11-23T01:00:00Z")), 0.0)
        assertEquals(2.0, CostEngine.deepSeekPeakMultiplier(Instant.parse("2026-11-23T03:59:59Z")), 0.0)
        assertEquals(1.0, CostEngine.deepSeekPeakMultiplier(Instant.parse("2026-11-23T04:00:00Z")), 0.0)
        assertEquals(2.0, CostEngine.deepSeekPeakMultiplier(Instant.parse("2026-11-23T09:59:59Z")), 0.0)
        assertEquals(1.0, CostEngine.deepSeekPeakMultiplier(Instant.parse("2026-11-23T10:00:00Z")), 0.0)
        assertEquals(1.0, CostEngine.deepSeekPeakMultiplier(Instant.parse("2026-11-23T00:59:59Z")), 0.0)
        assertEquals(1.0, CostEngine.deepSeekPeakMultiplier(saturdayPeakHour), 0.0)
    }

    @Test
    fun `a peak request on deepseek's own api costs twice the off-peak price`() {
        val peak = CostEngine.withDeepSeekHourCost(deepSeek, flash, usage, mondayPeak)!!
        assertEquals(2 * (0.15 + 0.6), peak.cost!!, 1e-9)
        val offPeak = CostEngine.withDeepSeekHourCost(deepSeek, flash, usage, mondayOffPeak)!!
        assertEquals(0.15 + 0.6, offPeak.cost!!, 1e-9)
    }

    @Test
    fun `the written cost wins in the chat total`() {
        val peak = CostEngine.withDeepSeekHourCost(deepSeek, flash, usage, mondayPeak)
        val message = me.rerere.ai.ui.UIMessage.assistant("done").copy(usage = peak)
        assertEquals(2 * (0.15 + 0.6), conversationCost(listOf(message)) { flash }!!.usd, 1e-9)
    }

    @Test
    fun `other hosts, priced usage and unpriced models are left alone`() {
        val openRouter = ProviderSetting.OpenAI(baseUrl = "https://openrouter.ai/api/v1")
        assertNull(CostEngine.withDeepSeekHourCost(openRouter, flash, usage, mondayPeak)!!.cost)
        val reported = usage.copy(cost = 0.01)
        assertSame(reported, CostEngine.withDeepSeekHourCost(deepSeek, flash, reported, mondayPeak))
        assertNull(CostEngine.withDeepSeekHourCost(deepSeek, Model(modelId = "deepseek-flash"), usage, mondayPeak)!!.cost)
        assertNull(CostEngine.withDeepSeekHourCost(deepSeek, flash, null, mondayPeak))
    }
}
