package me.rerere.rikkahub.ui.pages.stats

import me.rerere.ai.provider.Model
import me.rerere.rikkahub.data.db.entity.BackgroundUsageEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Background calls (journal, research, titles...) now count on the cost page. */
class BackgroundSpendTest {

    private fun row(source: String, model: String, prompt: Int, completion: Int, conversation: String = "", calls: Int = 1) =
        BackgroundUsageEntity(
            day = "2026-11-09", source = source, conversationId = conversation, modelId = model, calls = calls,
            promptTokens = prompt, completionTokens = completion, cachedTokens = 0, cacheWriteTokens = 0, reportedCostUsd = 0.0,
        )

    @Test
    fun `ledger rows join the cost totals like chat messages`() {
        val buckets = backgroundBuckets(listOf(row("title", "m-1", 100, 20, conversation = "c1"), row("judge", "m-1", 5, 5)))

        assertEquals(2, buckets.size)
        assertEquals("c1", buckets.first().conversationId)
        assertNull("a call outside any chat belongs to none", buckets.last().conversationId)
        assertEquals(100L, buckets.first().promptTokens)
    }

    @Test
    fun `the background card sums calls, tokens and cost per kind`() {
        val model = Model(modelId = "deepseek-chat", pricePromptPerToken = 1e-6, priceCompletionPerToken = 2e-6)
        val spend = backgroundSpendBySource(
            listOf(
                row("research", model.id.toString(), 1_000_000, 0, calls = 30),
                row("research", model.id.toString(), 0, 1_000_000, calls = 10),
                row("title", model.id.toString(), 1_000, 100, calls = 4),
            ),
        ) { id -> model.takeIf { it.id.toString() == id } }

        assertEquals(listOf("research", "title"), spend.map { it.source })
        val research = spend.first()
        assertEquals(40, research.calls)
        assertEquals(2_000_000L, research.totalTokens)
        assertTrue("research cost ${research.usd}", (research.usd ?: 0.0) > 2.9 && (research.usd ?: 0.0) < 3.1)
    }
}
