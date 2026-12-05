package me.rerere.rikkahub.data.ai.research

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ResearchBm25Test {

    private val units = listOf(
        "The Eiffel Tower is in Paris and was completed in 1889.",
        "Paris is the capital of France. Its population is about two million.",
        "Battery prices for home storage fell sharply in 2024 according to the report.",
        "Unrelated text about gardening and tomatoes.",
    )

    @Test
    fun `the unit that answers the query ranks first`() {
        val index = Bm25Index(units)
        assertEquals(2, index.top("home battery prices", 3).first())
        assertEquals(0, index.top("when was the Eiffel Tower completed", 3).first())
    }

    @Test
    fun `units without any query term are left out`() {
        val index = Bm25Index(units)
        assertTrue(3 !in index.top("battery prices", 10))
        assertTrue(index.top("zebra", 10).isEmpty())
    }

    @Test
    fun `plural and singular forms meet`() {
        assertEquals(researchTokens("models"), researchTokens("model"))
        assertEquals(listOf("glass"), researchTokens("glass"))
    }

    @Test
    fun `term frequency raises the score`() {
        val index = Bm25Index(listOf("solar solar solar panel", "solar panel"))
        val scores = index.scores("solar")
        assertTrue(scores[0] > scores[1])
    }

    @Test
    fun `cjk text without spaces still matches`() {
        val index = Bm25Index(listOf("我喜欢吃苹果", "今天天气很好"))
        assertEquals(0, index.top("苹果", 2).first())
    }

    @Test
    fun `rank fusion favours units ranked high by several rankings`() {
        val fused = reciprocalRankFusion(listOf(listOf(1, 2, 3), listOf(2, 1, 4), listOf(2, 5)))
        assertEquals(2, fused.first())
        assertEquals(setOf(1, 2, 3, 4, 5), fused.toSet())
    }
}
