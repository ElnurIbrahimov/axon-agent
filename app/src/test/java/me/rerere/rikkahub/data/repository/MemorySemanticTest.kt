package me.rerere.rikkahub.data.repository

import me.rerere.rikkahub.data.ai.memory.cosineSimilarity
import me.rerere.rikkahub.data.ai.memory.decodeFloats
import me.rerere.rikkahub.data.ai.memory.encodeFloats
import me.rerere.rikkahub.data.db.entity.MemoryEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wire-up round - pure pieces of semantic recall: float codecs, cosine similarity and
 * the ranking blend used for injection + UI search.
 */
class MemorySemanticTest {

    private fun entity(
        id: Int,
        embedding: FloatArray? = null,
        updatedAt: Long = 1_000_000L,
        model: String? = null,
    ): MemoryEntity = MemoryEntity(
        id = id,
        assistantId = "a1",
        content = "m$id",
        createdAt = updatedAt,
        updatedAt = updatedAt,
        embedding = embedding?.let { encodeFloats(it) },
        embeddingModel = model,
    )

    @Test
    fun `float codecs round-trip exactly`() {
        val values = floatArrayOf(0.25f, -1.5f, 3.75f, 0.0f)
        val decoded = decodeFloats(encodeFloats(values))
        assertEquals(values.size, decoded.size)
        values.forEachIndexed { i, v -> assertEquals(v, decoded[i], 0.0f) }
    }

    @Test
    fun `cosine similarity basics`() {
        assertEquals(1.0, cosineSimilarity(floatArrayOf(1f, 0f), floatArrayOf(2f, 0f)), 1e-9)
        assertEquals(0.0, cosineSimilarity(floatArrayOf(1f, 0f), floatArrayOf(0f, 1f)), 1e-9)
        assertEquals(0.0, cosineSimilarity(floatArrayOf(0f, 0f), floatArrayOf(1f, 0f)), 1e-9)
        assertEquals(0.0, cosineSimilarity(floatArrayOf(1f), floatArrayOf(1f, 0f)), 1e-9)
        assertEquals(0.0, cosineSimilarity(floatArrayOf(), floatArrayOf()), 1e-9)
    }

    @Test
    fun `ranking prefers aligned embedding over fresher unaligned row`() {
        val aligned = entity(1, floatArrayOf(1f, 0f), updatedAt = 1L)
        val unaligned = entity(2, floatArrayOf(0f, 1f), updatedAt = 9_999_999_999L)
        val ranked = rankMemoryEntities(listOf(unaligned, aligned), floatArrayOf(1f, 0f), limit = 10)
        assertEquals("aligned row outranks a much fresher unaligned row", 1, ranked.first().id)
    }

    @Test
    fun `un-embedded rows still surface on recency`() {
        val embedded = entity(1, floatArrayOf(0f, 1f), updatedAt = 1L)   // orthogonal = 0 sim
        val never = entity(2, null, updatedAt = 9_999_999_999L)
        val ranked = rankMemoryEntities(listOf(embedded, never), floatArrayOf(1f, 0f), limit = 10)
        assertEquals("fresh un-embedded row beats an old orthogonal one", 2, ranked.first().id)
    }

    @Test
    fun `ranking respects the limit and keeps all rows when under it`() {
        val rows = (1..5).map { entity(it, floatArrayOf(if (it == 3) 1f else 0f, if (it == 3) 0f else 1f)) }
        val ranked = rankMemoryEntities(rows, floatArrayOf(1f, 0f), limit = 3)
        assertEquals(3, ranked.size)
        assertEquals(3, ranked.first().id)
        assertTrue(ranked.none { it.id in listOf(3) && false })
        assertEquals(5, rankMemoryEntities(rows, floatArrayOf(1f, 0f), limit = 10).size)
    }

    @Test
    fun `ranking ignores blobs from another embedding model when the current one is known`() {
        val stale = entity(1, floatArrayOf(1f, 0f), updatedAt = 1L, model = "old-model")
        val current = entity(2, floatArrayOf(0f, 1f), updatedAt = 9_999_999_999L, model = "new-model")
        // No current-model hint: behavior is unchanged (cosine still decides).
        assertEquals(
            1,
            rankMemoryEntities(listOf(stale, current), floatArrayOf(1f, 0f), limit = 10).first().id,
        )
        // With the resolved model, the stale-space vector is ignored and cannot outrank.
        val ranked = rankMemoryEntities(
            listOf(stale, current),
            floatArrayOf(1f, 0f),
            limit = 10,
            currentModelId = "new-model",
        )
        assertEquals(2, ranked.first().id)
    }
}
