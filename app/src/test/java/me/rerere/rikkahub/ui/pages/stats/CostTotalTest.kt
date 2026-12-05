package me.rerere.rikkahub.ui.pages.stats

import me.rerere.rikkahub.data.ai.cost.CostEstimate
import me.rerere.rikkahub.data.db.dao.MessageCostBucket
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * deep-10 D3-M2 - a model deleted from the catalog (or a row persisted without a model id)
 * cannot be priced. The old sum quietly dropped those rows, so the headline total shrank
 * whenever the user tidied their provider list. The total now reports how much was left out.
 */
class CostTotalTest {

    private fun bucket(modelId: String?, day: String = "2026-10-17") =
        MessageCostBucket(day = day, modelId = modelId, promptTokens = 1000, completionTokens = 500)

    @Test
    fun `unpriced rows are counted, not silently dropped`() {
        val total = costTotalOf(
            listOf(
                bucket("a") to CostEstimate(usd = 1.0, estimated = false),
                bucket(null) to null,
                bucket("gone") to null,
            ),
        )
        assertEquals(1.0, total.usd!!, 1e-9)
        assertEquals(2, total.unpricedBuckets)
        assertEquals(false, total.estimated)
    }

    @Test
    fun `a fully unpriced window reads as no total, with the count`() {
        val total = costTotalOf(listOf(bucket("gone") to null))
        assertNull(total.usd)
        assertEquals(1, total.unpricedBuckets)
    }

    @Test
    fun `an estimated row still marks the total estimated`() {
        val total = costTotalOf(listOf(bucket("a") to CostEstimate(usd = 0.5, estimated = true)))
        assertTrue(total.estimated)
        assertEquals(0, total.unpricedBuckets)
    }

    @Test
    fun `an empty window has no total and nothing unpriced`() {
        val total = costTotalOf(emptyList())
        assertNull(total.usd)
        assertEquals(0, total.unpricedBuckets)
    }
}
