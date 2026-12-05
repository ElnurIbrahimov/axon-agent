package me.rerere.rikkahub.data.repository

import me.rerere.rikkahub.data.ai.memory.encodeFloats
import me.rerere.rikkahub.data.db.entity.MemoryEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Memory SOTA program - the fused ranking: RRF over the vector + lexical arms, blended
 * with usage reinforcement and recency (fused*0.70 + usage*0.15 + recency*0.15).
 */
class MemoryRankingFusionTest {

    private fun entity(
        id: Int,
        content: String,
        usedCount: Int = 0,
        updatedAt: Long? = null,
        embedding: FloatArray? = null,
        model: String? = "m",
    ) = MemoryEntity(
        id = id,
        assistantId = "a",
        content = content,
        usedCount = usedCount,
        updatedAt = updatedAt,
        embedding = embedding?.let { encodeFloats(it) },
        embeddingModel = model,
    )

    @Test
    fun `an explicit lexical hit outranks a weakly-related vector stranger`() {
        val vector = floatArrayOf(1f, 0f)
        val aboutQuery = entity(1, "User's sister is named Nigar", embedding = floatArrayOf(0.5f, 0.866f))
        val stranger = entity(2, "Totally unrelated gardening note", embedding = floatArrayOf(0.9f, 0.435f))

        val ranked = rankMemoryEntitiesFull(
            entities = listOf(stranger, aboutQuery),
            queryVector = vector,
            limit = 10,
            currentModelId = "m",
            query = "what is my sister called",
        )

        assertEquals("lexical+s vector arm wins the RRF", 1, ranked.first().entity.id)
        assertTrue(ranked.first().lexicalHits >= 1)
        assertEquals("stranger keeps its raw similarity for the search floor", 2, ranked.last().entity.id)
    }

    @Test
    fun `lexical fallback matches word boundaries and tags, not substrings`() {
        // dig 03 F8 - the no-embedding fallback shares the fused arm's matcher now.
        val chair = entity(1, "User bought a chair")
        // ("lives in Tokyo" - no standalone "to": the OLD substring matcher hit "tokyo" for "to".)
        val tokyo = entity(2, "User lives in Tokyo", updatedAt = 1_000L)
        val tagged = MemoryEntity(
            id = 3,
            assistantId = "a",
            content = "Sister's birthday is in May",
            usedCount = 0,
            updatedAt = null,
            tags = "nigar",
            embedding = null,
            embeddingModel = null,
        )

        // "is"/"to" used to substring-hit inside "chair"/"Tokyo".
        assertEquals(emptyList<Int>(), rankMemoryEntitiesLexical(listOf(chair, tokyo), "is to", 10).map { it.id })
        // A tag-only token now reaches the row.
        assertEquals(listOf(3), rankMemoryEntitiesLexical(listOf(tagged), "nigar", 10).map { it.id })
        // Ordinary word hits still rank.
        assertEquals(listOf(2), rankMemoryEntitiesLexical(listOf(chair, tokyo), "tokyo", 10).map { it.id })
    }

    @Test
    fun `linked entity names make a memory reachable by the name alone`() {
        // dig 03 F9 - "Nigar" is nowhere in the content; only the entity link carries it.
        val sister = entity(1, "User's sister has a birthday in May")
        val names = mapOf(1 to listOf("Nigar"))

        assertEquals(
            listOf(1),
            rankMemoryEntitiesLexical(listOf(sister), "nigar", 10, entityNamesByMemoryId = names).map { it.id },
        )
        // Without the map the row stays unreachable, pinning why the map matters.
        assertTrue(rankMemoryEntitiesLexical(listOf(sister), "nigar", 10).isEmpty())

        val vector = floatArrayOf(1f, 0f)
        val ranked = rankMemoryEntitiesFull(
            listOf(sister), vector, 10, "m",
            query = "nigar",
            entityNamesByMemoryId = names,
        )
        assertTrue("fused lexical arm sees the entity name", ranked.first().lexicalHits >= 1)
    }

    @Test
    fun `entity names normalize surrounding punctuation away`() {
        // dig 03 F10 - "sarah!" and "Sarah," key to the same normalized entity name.
        assertEquals("sarah", normalizeEntityName("  Sarah!  "))
        assertEquals("sarah", normalizeEntityName("Sarah,"))
        assertEquals("nigar m", normalizeEntityName("Nigar \u2014 M."))
    }

    @Test
    fun `the secondary arm lifts rows the primary message alone would miss`() {
        // dig 03 F12 - primary = the follow-up ("and his sister?"); the previous message
        // is the arm that actually anchors the fact. Without it the unrelated row wins.
        val primary = floatArrayOf(1f, 0f)
        val secondary = floatArrayOf(0f, 1f)
        val aboutPrevious = entity(1, "User's brother loves astronomy", usedCount = 20, embedding = floatArrayOf(0f, 1f))
        val aboutPrimary = entity(2, "Weather smalltalk note", embedding = floatArrayOf(1f, 0f))

        val without = rankMemoryEntitiesFull(listOf(aboutPrevious, aboutPrimary), primary, 10, "m")
        assertEquals("primary alone ranks the wrong row first", 2, without.first().entity.id)

        val with = rankMemoryEntitiesFull(
            listOf(aboutPrevious, aboutPrimary), primary, 10, "m",
            secondaryVector = secondary,
        )
        assertEquals("the secondary arm promotes the anchored row", 1, with.first().entity.id)
    }

    @Test
    fun `usage reinforcement lifts an equally-relevant row`() {
        val vector = floatArrayOf(1f, 0f)
        val used = entity(1, "User lives in Baku", usedCount = 20, embedding = floatArrayOf(1f, 0f))
        val fresh = entity(2, "User lives in Berlin", usedCount = 0, embedding = floatArrayOf(1f, 0f))

        val ranked = rankMemoryEntitiesFull(listOf(fresh, used), vector, 10, "m")

        assertEquals(1, ranked.first().entity.id)
        assertTrue(usageBoost(20) > usageBoost(0))
        assertEquals(1.0, usageBoost(20), 0.0001)
        assertEquals(0.0, usageBoost(0), 0.0)
    }

    @Test
    fun `recency orders the signal-less tail`() {
        val vector = floatArrayOf(1f, 0f)
        val old = entity(1, "note a", updatedAt = 1_000L)
        val recent = entity(2, "note b", updatedAt = System.currentTimeMillis())

        val ranked = rankMemoryEntitiesFull(listOf(old, recent), vector, 10, "m")

        assertEquals(2, ranked.first().entity.id)
    }

    @Test
    fun `a lexical-only row keeps a non-zero score without any embedding`() {
        val vector = floatArrayOf(1f, 0f)
        val embedded = entity(1, "gardening note", embedding = floatArrayOf(1f, 0f))
        val lexicalOnly = entity(2, "User's dentist is Dr. Ali")

        val ranked = rankMemoryEntitiesFull(
            entities = listOf(embedded, lexicalOnly),
            queryVector = vector,
            limit = 10,
            currentModelId = "m",
            query = "dentist",
        )

        // Both rows rank #0 in their own arm, so the RRF ties; the point is that the
        // lexical-only row scores non-zero without any embedding at all.
        assertTrue(ranked.all { it.score > 0.0 })
        val lexical = ranked.first { it.entity.id == 2 }
        assertEquals(0.0, lexical.similarity, 0.0)
        assertTrue(lexical.lexicalHits >= 1)
        assertTrue(lexical.score > 0.0)
    }

    @Test
    fun `legacy views keep the historical shape`() {
        val vector = floatArrayOf(1f, 0f)
        val row = entity(1, "User lives in Baku", embedding = floatArrayOf(1f, 0f))
        assertEquals(listOf(1), rankMemoryEntities(listOf(row), vector, 10, "m").map { it.id })
        assertEquals(1, rankMemoryEntitiesScored(listOf(row), vector, 10, "m").single().first.id)
    }
}
