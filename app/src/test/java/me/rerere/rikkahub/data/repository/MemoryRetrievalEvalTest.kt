package me.rerere.rikkahub.data.repository

import me.rerere.rikkahub.data.ai.memory.encodeFloats
import me.rerere.rikkahub.data.db.entity.MemoryEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * dig 03 F23 - golden-set retrieval evaluation scaffold.
 *
 * Unit tests pin retrieval MECHANICS; this file pins retrieval QUALITY on a labeled fixture:
 * a small store with hand-placed vectors, tags and entity links, and (query -> expected id)
 * pairs asserted at Recall@3 / Precision@1. Extend the fixture when tuning thresholds
 * (F5-F8, F16): a change that drops a pair here is a regression the mechanic tests cannot see.
 */
class MemoryRetrievalEvalTest {

    private fun memory(
        id: Int,
        content: String,
        embedding: FloatArray? = null,
        model: String? = "m",
        tags: String? = null,
    ) = MemoryEntity(
        id = id,
        assistantId = "a1",
        content = content,
        usedCount = 0,
        updatedAt = 1_000L + id,
        tags = tags,
        embedding = embedding?.let { encodeFloats(it) },
        embeddingModel = model,
    )

    /** The golden store: one fact per axis, so each query has exactly one right answer. */
    private val store = listOf(
        memory(1, "User lives in Baku", floatArrayOf(1f, 0f, 0f)),
        memory(2, "User's sister has a birthday in May", floatArrayOf(0.9f, 0.3f, 0f), tags = "family"),
        memory(3, "User loves coffee", floatArrayOf(0f, 1f, 0f)),
        memory(4, "User's dog is called Rex", floatArrayOf(0f, 0.9f, 0.3f)),
        memory(5, "User is allergic to peanuts", floatArrayOf(0f, 0f, 1f)),
        memory(6, "User visited Berlin last spring", floatArrayOf(0.7f, 0f, 0.4f)),
    )

    /** (query, query vector, expected top id) - the labeled evaluation set. */
    private val golden = listOf(
        Triple("where does the user live", floatArrayOf(1f, 0f, 0f), 1),
        Triple("what does the user drink", floatArrayOf(0f, 1f, 0f), 3),
        Triple("my sister", floatArrayOf(0.9f, 0.3f, 0f), 2),
        Triple("peanut allergy", floatArrayOf(0f, 0f, 1f), 5),
    )

    private fun recallAtK(ranked: List<Int>, expected: Int, k: Int): Boolean =
        expected in ranked.take(k)

    @Test
    fun `golden set clears Recall@3 and Precision@1 with live vectors`() {
        for ((query, vector, expected) in golden) {
            val ranked = rankMemoryEntitiesFull(store, vector, 6, "m", query = query).map { it.entity.id }
            assertTrue("Recall@3 for \"$query\" got ranked=$ranked", recallAtK(ranked, expected, 3))
            assertEquals("Precision@1 for \"$query\" got ranked=$ranked", expected, ranked.first())
        }
    }

    @Test
    fun `entity names recall the linked memory when the query names it`() {
        val names = mapOf(2 to listOf("Nigar"))
        val ranked = rankMemoryEntitiesLexical(store, "nigar", 6, entityNamesByMemoryId = names).map { it.id }
        assertTrue("entity-name query got ranked=$ranked", recallAtK(ranked, 2, 3))
        assertEquals(2, ranked.first())
    }

    @Test
    fun `stale-model vectors fall back to lexical quality without crashing`() {
        val stale = store.map { it.copy(embeddingModel = "old-m") }
        val ranked = rankMemoryEntitiesFull(stale, floatArrayOf(0f, 1f, 0f), 6, "m", query = "coffee")
            .map { it.entity.id }
        assertEquals("lexical arm must carry the stale set", 3, ranked.first())
    }

    @Test
    fun `a query with no signal returns filler rows with zero similarity and zero hits`() {
        // No-signal turns are the F16 class: document that the ranking layer produces
        // filler (callers cap it), never fake similarity.
        val ranked = rankMemoryEntitiesFull(store, floatArrayOf(0f, 0f, 0f), 6, "m", query = "zzzq")
        assertTrue(ranked.isNotEmpty())
        assertTrue(ranked.all { it.similarity == 0.0 && it.lexicalHits == 0 })
    }
}
