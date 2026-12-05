package me.rerere.rikkahub.data.ai.telemetry

import me.rerere.rikkahub.data.db.entity.ProviderTelemetryEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SOTA round - pins the provider-health aggregation (percentiles, success rate, grouping).
 */
class ProviderHealthTest {

    private fun row(
        provider: String,
        model: String,
        ttft: Long?,
        total: Long? = 100,
        outcome: String = "ok",
    ) = ProviderTelemetryEntity(
        ts = 0,
        provider = provider,
        model = model,
        ttftMs = ttft,
        totalMs = total,
        outcome = outcome,
        errorKind = null,
        source = "chat",
    )

    @Test
    fun `nearest-rank percentile matches small-sample expectations`() {
        val sorted = listOf(10L, 20L, 30L, 40L, 50L)
        assertEquals(30L, percentile(sorted, 0.50))
        assertEquals(50L, percentile(sorted, 0.95))
        assertEquals(10L, percentile(sorted, 0.10))
        assertEquals(null, percentile(emptyList(), 0.5))
        assertEquals(7L, percentile(listOf(7L), 0.95))
    }

    @Test
    fun `aggregation groups by provider and model with success rate`() {
        val rows = listOf(
            row("OpenAi", "gpt-x", ttft = 100),
            row("OpenAi", "gpt-x", ttft = 200),
            row("OpenAi", "gpt-x", ttft = 300, outcome = "error"),
            row("Claude", "sonnet", ttft = 50),
        )
        val stats = computeProviderHealth(rows)
        assertEquals(2, stats.size)
        val openai = stats.first { it.provider == "OpenAi" }
        assertEquals(3, openai.samples)
        assertEquals(2, openai.okSamples)
        assertTrue(kotlin.math.abs(openai.successRate - 2.0 / 3.0) < 1e-9)
        assertEquals(200L, openai.p50TtftMs)
        assertEquals(300L, openai.p95TtftMs)
        val claude = stats.first { it.provider == "Claude" }
        assertEquals(1.0, claude.successRate, 1e-9)
    }

    @Test
    fun `rows without ttft do not break percentiles`() {
        val rows = listOf(
            row("OpenAi", "gpt-x", ttft = null),
            row("OpenAi", "gpt-x", ttft = 400),
        )
        val stats = computeProviderHealth(rows).single()
        assertEquals(2, stats.samples)
        assertEquals(400L, stats.p50TtftMs)
    }

    @Test
    fun `two openai-compatible hosts are told apart`() {
        // Both used to be labelled "OpenAI" by class, so one host's outage pushed the same model
        // on the other host to the back of the failover chain.
        val deepseek = me.rerere.ai.provider.ProviderSetting.OpenAI(name = "DeepSeek")
        val openrouter = me.rerere.ai.provider.ProviderSetting.OpenAI(name = "OpenRouter")
        val a = providerModelKey(providerLabel(deepseek), "deepseek-chat")
        val b = providerModelKey(providerLabel(openrouter), "deepseek-chat")
        assertTrue(a != b)
        assertEquals("OpenAI", providerLabel(me.rerere.ai.provider.ProviderSetting.OpenAI(name = "  ")))
    }
}
