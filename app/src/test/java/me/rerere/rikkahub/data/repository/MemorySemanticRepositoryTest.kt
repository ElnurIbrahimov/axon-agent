package me.rerere.rikkahub.data.repository

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.ai.memory.EmbeddingGateway
import me.rerere.rikkahub.data.ai.memory.encodeFloats
import me.rerere.rikkahub.data.db.dao.MemoryDAO
import me.rerere.rikkahub.data.db.entity.MemoryEntity
import me.rerere.rikkahub.data.db.entity.MemoryRevisionEntity
import me.rerere.rikkahub.data.db.entity.MemoryEntityLinkEntity
import me.rerere.rikkahub.data.db.entity.MemoryEntityRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wire-up round - repository-level semantic behavior: writes enqueue embedding, recall
 * ranks against the query, and every unavailable path falls back cleanly.
 */
class MemorySemanticRepositoryTest {

    private class FakeMemoryDAO : MemoryDAO {
        override suspend fun entityNamesByMemory(assistantId: String): List<me.rerere.rikkahub.data.db.dao.MemoryEntityNameRow> = emptyList()
        override suspend fun pruneRevisions(cutoff: Long): Int = 0
        override suspend fun recentAll(limit: Int): List<MemoryEntity> = rows.take(limit)

        val rows = mutableListOf<MemoryEntity>()
        private var nextId = 1

        override fun getMemoriesOfAssistantFlow(assistantId: String): Flow<List<MemoryEntity>> =
            flowOf(rows.filter { it.assistantId == assistantId })

        override suspend fun contentsOfAssistant(assistantId: String) =
            rows.filter { it.assistantId == assistantId }.map { me.rerere.rikkahub.data.db.dao.MemoryContentRow(it.id, it.content) }

        override suspend fun memoriesWithoutVectors(assistantId: String): List<MemoryEntity> =
            rows.filter { it.assistantId == assistantId }.map { it.copy(embedding = null) }

        override suspend fun adoptLegacyEmbeddings(legacyKey: String, key: String, bytes: Int): Int = 0

        override suspend fun firstEmbeddedUnder(legacyKey: String): MemoryEntity? =
            rows.filter { it.embeddingModel == legacyKey && it.embedding != null }.minByOrNull { it.id }

        override suspend fun rankingRows(assistantId: String, model: String, cap: Int): List<MemoryEntity> {
            val pool = rows.filter { it.assistantId == assistantId }
            val kept = pool.filter { it.embeddingModel == model && it.embedding != null }
                .sortedWith(compareByDescending<MemoryEntity> { it.pinned }.thenByDescending { it.updatedAt ?: it.createdAt ?: 0L }.thenByDescending { it.id })
                .take(cap)
                .mapTo(HashSet()) { it.id }
            return pool.map { if (it.id in kept) it else it.copy(embedding = null) }
        }

        override suspend fun trashPools(): List<me.rerere.rikkahub.data.db.dao.MemoryTrashPool> =
            trash.groupBy { it.assistantId }.map { (pool, rows) -> me.rerere.rikkahub.data.db.dao.MemoryTrashPool(pool, rows.size, rows.maxOf { it.deletedAt }) }

        override suspend fun getMemoriesOfAssistant(assistantId: String): List<MemoryEntity> =
            rows.filter { it.assistantId == assistantId }

        // audit-2026-10-27 5.1 - the bounded scan, same order the SQL uses.
        override suspend fun recallScan(assistantId: String, limit: Int): List<MemoryEntity> =
            rows.filter { it.assistantId == assistantId }
                .sortedWith(
                    compareByDescending<MemoryEntity> { it.pinned }
                        .thenByDescending { it.updatedAt ?: it.createdAt ?: 0L },
                )
                .take(limit)

        override suspend fun countOfAssistant(assistantId: String): Int =
            rows.count { it.assistantId == assistantId }

        override suspend fun getMemoryById(id: Int): MemoryEntity? = rows.find { it.id == id }

        override suspend fun getByIds(ids: List<Int>): List<MemoryEntity> = rows.filter { it.id in ids }

        override suspend fun insertMemory(memory: MemoryEntity): Long {
            val id = nextId++
            rows.add(memory.copy(id = id))
            return id.toLong()
        }

        override suspend fun deleteMemory(id: Int) {
            rows.removeAll { it.id == id }
        }

        /** Ten-lens 2026-10-11 L5-F6 - the fakes track no entity links; the delete
         *  contract only needs the member to exist. */
        override suspend fun deleteLinksForMemory(memoryId: Int) = Unit
        /** deep-10 C24 - contract only; the fakes do not model the link table. */
        override suspend fun reassignLinks(fromId: Int, toId: Int) = Unit
        override suspend fun pruneOrphanEntities(createdBefore: Long): Int = 0

        override suspend fun deleteMemoriesOfAssistant(assistantId: String) {
            rows.removeAll { it.assistantId == assistantId }
        }

        override suspend fun setPinned(id: Int, pinned: Boolean) {
            rows.replaceAll { if (it.id == id) it.copy(pinned = pinned) else it }
        }

        override suspend fun markUsed(ids: List<Int>, usedAtMs: Long) {
            rows.replaceAll { if (it.id in ids) it.copy(lastUsedAt = usedAtMs, usedCount = it.usedCount + 1) else it }
        }

        override suspend fun updateEmbedding(id: Int, embedding: ByteArray?, model: String?) {
            val i = rows.indexOfFirst { it.id == id }
            if (i >= 0) rows[i] = rows[i].copy(embedding = embedding, embeddingModel = model)
        }

        override suspend fun updateContentClearingEmbedding(id: Int, content: String, updatedAt: Long) {
            val i = rows.indexOfFirst { it.id == id }
            if (i >= 0) {
                rows[i] = rows[i].copy(
                    content = content,
                    updatedAt = updatedAt,
                    embedding = null,
                    embeddingModel = null,
                )
            }
        }

        // Memory SOTA program - revision trail support on the fake.
        val revisions = mutableListOf<MemoryRevisionEntity>()
        private var nextRevisionId = 1L

        override suspend fun insertRevision(revision: MemoryRevisionEntity): Long {
            val id = nextRevisionId++
            revisions.add(revision.copy(id = id))
            return id
        }

        override suspend fun revisionsFor(memoryId: Int): List<MemoryRevisionEntity> =
            revisions.filter { it.memoryId == memoryId }
                .sortedWith(compareByDescending<MemoryRevisionEntity> { it.validTo }.thenByDescending { it.id })

        override suspend fun getRevision(id: Long): MemoryRevisionEntity? = revisions.find { it.id == id }

        override suspend fun recentRevisionsFor(ids: List<Int>, sinceMs: Long): List<MemoryRevisionEntity> =
            revisions.filter { it.memoryId in ids && it.validTo >= sinceMs }
                .sortedWith(compareByDescending<MemoryRevisionEntity> { it.validTo }.thenByDescending { it.id })

        override suspend fun reassignRevisions(fromId: Int, toId: Int) {
            revisions.replaceAll { if (it.memoryId == fromId) it.copy(memoryId = toId) else it }
        }

        override suspend fun reassignNonDeleteRevisions(fromId: Int, toId: Int) {
            // 2026-10-22 ten-lens L04-4 - the delete row stays on the dead id.
            revisions.replaceAll { row ->
                if (row.memoryId == fromId && row.reason != "delete") row.copy(memoryId = toId) else row
            }
        }

        override suspend fun setReviewedAt(id: Int, reviewedAt: Long) {
            rows.replaceAll { if (it.id == id) it.copy(reviewedAt = reviewedAt) else it }
        }

        // Memory SOTA program - v41 entity/link/tag support on the fake.
        val entities = mutableListOf<MemoryEntityRow>()
        private var nextEntityId = 1L
        val entityLinks = mutableListOf<MemoryEntityLinkEntity>()

        override suspend fun getEntityByNormalized(assistantId: String, normalized: String): MemoryEntityRow? =
            entities.find { it.assistantId == assistantId && it.normalizedName == normalized }

        override suspend fun insertEntity(entity: MemoryEntityRow): Long {
            val id = nextEntityId++
            entities.add(entity.copy(id = id))
            return id
        }

        override suspend fun entitiesOfAssistant(assistantId: String): List<MemoryEntityRow> =
            entities.filter { it.assistantId == assistantId }.sortedBy { it.name }

        override suspend fun setEntityType(id: Long, type: String) {
            entities.replaceAll { if (it.id == id) it.copy(type = type) else it }
        }

        override suspend fun allEntities(): List<MemoryEntityRow> = entities.toList()

        override suspend fun setEntityNormalized(id: Long, normalized: String) {
            entities.replaceAll { if (it.id == id) it.copy(normalizedName = normalized) else it }
        }

        override suspend fun reassignEntityLinks(fromId: Long, toId: Long) = Unit

        override suspend fun deleteEntityLinks(entityId: Long) = Unit

        override suspend fun deleteEntityLink(memoryId: Int, entityId: Long) {}
        override suspend fun deleteEntity(entityId: Long) {
            entities.removeAll { it.id == entityId }
        }

        override suspend fun insertEntityLink(link: MemoryEntityLinkEntity): Long {
            if (entityLinks.any { it.memoryId == link.memoryId && it.entityId == link.entityId }) return -1
            entityLinks.add(link)
            return link.id
        }

        override suspend fun entitiesForMemory(memoryId: Int): List<MemoryEntityRow> =
            entityLinks.filter { it.memoryId == memoryId }
                .mapNotNull { link -> entities.find { it.id == link.entityId } }
                .sortedBy { it.name }

        override suspend fun memoriesForEntity(entityId: Long): List<MemoryEntity> =
            entityLinks.filter { it.entityId == entityId }
                .mapNotNull { link -> rows.find { it.id == link.memoryId } }

        override suspend fun setTags(id: Int, tags: String?) {
            rows.replaceAll { if (it.id == id) it.copy(tags = tags) else it }
        }

        override suspend fun getMemoriesNeedingEmbedding(model: String, limit: Int): List<MemoryEntity> =
            rows.filter { it.embedding == null || it.embeddingModel == null || it.embeddingModel != model }
                .take(limit)
        override suspend fun countCreatedBetween(startMs: Long, endMs: Long): Int = 0
        override suspend fun decayRows(profilePattern: String) =
            rows.filterNot { it.assistantId.startsWith(profilePattern.removeSuffix("%")) }.map {
                me.rerere.rikkahub.data.db.dao.MemoryDecayRow(it.id, it.pinned, it.usedCount, it.createdAt, it.updatedAt, it.lastUsedAt, it.tags, content = it.content)
            }

        override suspend fun entityIdsForMemory(memoryId: Int): List<Long> = emptyList()
        // v60 "Recently deleted" bin.
        val trash = mutableListOf<me.rerere.rikkahub.data.db.entity.MemoryTrashEntity>()
        override suspend fun insertTrash(row: me.rerere.rikkahub.data.db.entity.MemoryTrashEntity): Long {
            val id = (trash.maxOfOrNull { it.id } ?: 0L) + 1
            trash += row.copy(id = id)
            return id
        }
        override suspend fun trashFor(scopes: List<String>) =
            trash.filter { it.assistantId in scopes }.sortedByDescending { it.deletedAt }
        override suspend fun trashById(id: Long) = trash.firstOrNull { it.id == id }
        override suspend fun deleteTrash(id: Long) { trash.removeAll { it.id == id } }
        override suspend fun pruneOrphanRevisions(): Int = 0
        override suspend fun pruneTrash(cutoff: Long): Int {
            val before = trash.size
            trash.removeAll { it.deletedAt < cutoff }
            return before - trash.size
        }
        // audit-2026-10-23 2.6 - provenance clear on conversation delete (unused here).
        override suspend fun clearSourceConversation(conversationId: String): Int = 0
        override suspend fun clearRevisionSourceConversation(conversationId: String): Int = 0
        // audit-2026-10-23 4.1 - the entity link must join rows of the same assistant.
        override suspend fun assistantIdOfMemory(memoryId: Int): String? =
            rows.firstOrNull { it.id == memoryId }?.assistantId
    }


    private class FakeGateway(
        var queryVector: FloatArray? = floatArrayOf(1f, 0f),
        var backfillResult: Int = 0,
        var modelId: String? = "test-model",
        var embedDelayMs: Long = 0,
        var onEmbed: (() -> Unit)? = null,
    ) : EmbeddingGateway {
        val enqueued = mutableListOf<Pair<Int, String>>()

        override fun enqueue(memoryId: Int, content: String) {
            enqueued.add(memoryId to content)
        }

        override suspend fun embedText(text: String): FloatArray? {
            kotlinx.coroutines.delay(embedDelayMs)
            onEmbed?.invoke()
            onEmbed = null
            return queryVector
        }

        override suspend fun backfill(batchSize: Int): Int = backfillResult

        override suspend fun currentModelId(): String? = modelId
    }

    private fun seed(
        dao: FakeMemoryDAO,
        id: Int,
        embedding: FloatArray,
        updatedAt: Long,
        model: String? = "test-model",
    ): MemoryEntity {
        val row = MemoryEntity(
            id = id,
            assistantId = "a1",
            content = "m$id",
            createdAt = updatedAt,
            updatedAt = updatedAt,
            embedding = encodeFloats(embedding),
            embeddingModel = model,
        )
        dao.rows.add(row)
        return row
    }

    @Test
    fun `searchForTool returns semantic ranking when available`() = runBlocking {
        val dao = FakeMemoryDAO()
        seed(dao, 1, floatArrayOf(1f, 0f), updatedAt = 1L)
        seed(dao, 2, floatArrayOf(0f, 1f), updatedAt = 9_999_999L)
        val repo = MemoryRepository(dao, FakeGateway(queryVector = floatArrayOf(1f, 0f)))

        val results = repo.searchForTool("a1", "anything", limit = 5)

        assertEquals(1, results.first().id)
    }

    private class RecordingDispatcher : kotlinx.coroutines.CoroutineDispatcher() {
        var dispatches = 0
            private set

        override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
            dispatches++
            block.run()
        }
    }

    @Test
    fun `semantic ranking runs on the compute dispatcher`() = runBlocking {
        val dao = FakeMemoryDAO()
        seed(dao, 1, floatArrayOf(1f, 0f), updatedAt = 1L)
        val repo = MemoryRepository(dao, FakeGateway(queryVector = floatArrayOf(1f, 0f)))
        val recorder = RecordingDispatcher()
        repo.computeDispatcher = recorder

        val results = repo.searchForTool("a1", "anything", limit = 5)

        assertEquals(1, results.first().id)
        // Ten-lens 06-P2: blob decode + cosine work must leave the caller thread.
        assertTrue("ranking dispatched onto the compute dispatcher", recorder.dispatches > 0)
    }

    @Test
    fun `recall does not wait on a slow embedding provider`() = kotlinx.coroutines.test.runTest {
        // R5.3: a provider stuck for a minute (or busy with a backfill) used to hold the reply
        // back that long. Recall now gives it 3 s, then serves the keyword match.
        val dao = FakeMemoryDAO()
        dao.rows.add(MemoryEntity(id = 1, assistantId = "a1", content = "Sister works as a nurse", createdAt = 1, updatedAt = 1,
            embedding = encodeFloats(floatArrayOf(0f, 1f)), embeddingModel = "test-model"))
        dao.rows.add(MemoryEntity(id = 2, assistantId = "a1", content = "Likes tea", createdAt = 1, updatedAt = 2,
            embedding = encodeFloats(floatArrayOf(1f, 0f)), embeddingModel = "test-model"))
        val repo = MemoryRepository(dao, FakeGateway(queryVector = floatArrayOf(1f, 0f), embedDelayMs = 60_000))
        repo.computeDispatcher = kotlinx.coroutines.test.StandardTestDispatcher(testScheduler)

        val served = repo.getMemoriesForInjectionSemantic("a1", "what does my sister do as a nurse")

        assertTrue("recall waited ${testScheduler.currentTime} ms", testScheduler.currentTime <= MemoryRepository.RECALL_EMBED_BUDGET_MS + 500)
        assertEquals(1, served.first().id)
    }

    @Test
    fun `a merge never overwrites an edit saved while it was prepared`() = runBlocking {
        // R5.9: extraction read the pool, embedded the new fact, then wrote the merged text over
        // whatever the row said by then.
        val dao = FakeMemoryDAO()
        val id = dao.insertMemory(
            MemoryEntity(assistantId = "a1", content = "User lives in Baku", createdAt = 1, updatedAt = 1,
                embedding = encodeFloats(floatArrayOf(1f, 0f)), embeddingModel = "test-model"),
        ).toInt()
        val gateway = FakeGateway(queryVector = floatArrayOf(1f, 0f))
        gateway.onEmbed = {
            dao.rows.replaceAll { if (it.id == id) it.copy(content = "User lives in Ganja now") else it }
        }
        val repo = MemoryRepository(dao, gateway)

        repo.reconcileExtracted("a1", "User lives in Baku, in the old city near the sea front")

        assertEquals("User lives in Ganja now", dao.rows.first { it.id == id }.content)
        assertTrue(dao.rows.any { it.content == "User lives in Baku, in the old city near the sea front" })
    }

    @Test
    fun `function words are not hits and rare words weigh more`() = runBlocking {
        // R5.5: "what", "is" and "my" used to be hits, so a row saying them outranked the one
        // about the sister.
        assertEquals(listOf("sister", "job"), memoryQueryTokens("what is my sister's job"))
        val dao = FakeMemoryDAO()
        dao.rows.add(MemoryEntity(id = 1, assistantId = "a1", content = "Sister is a nurse at the city hospital", createdAt = 1, updatedAt = 1))
        dao.rows.add(MemoryEntity(id = 2, assistantId = "a1", content = "What is my favourite colour: blue", createdAt = 1, updatedAt = 2))
        val repo = MemoryRepository(dao, FakeGateway(modelId = null))

        assertEquals(listOf(1), repo.searchForTool("a1", "what is my sister's job", limit = 5).map { it.id })
    }

    @Test
    fun `searchForTool returns newest-first for a blank query`() = runBlocking {
        val dao = FakeMemoryDAO()
        seed(dao, 1, floatArrayOf(1f, 0f), updatedAt = 1L)
        seed(dao, 2, floatArrayOf(0f, 1f), updatedAt = 9_999_999L)
        val repo = MemoryRepository(dao, FakeGateway(queryVector = null))

        val results = repo.searchForTool("a1", "   ", limit = 5)

        // Ten-lens 06-P3 - browse-by-recency, not DAO insertion order.
        assertEquals(listOf(2, 1), results.map { it.id })
    }

    @Test
    fun `searchForTool falls back to token matching without embeddings`() = runBlocking {
        val dao = FakeMemoryDAO()
        dao.rows.add(MemoryEntity(id = 1, assistantId = "a1", content = "User loves coffee", createdAt = 1, updatedAt = 3))
        dao.rows.add(MemoryEntity(id = 2, assistantId = "a1", content = "User has a dog named Rex", createdAt = 1, updatedAt = 2))
        dao.rows.add(MemoryEntity(id = 3, assistantId = "a1", content = "Likes tea", createdAt = 1, updatedAt = 1))
        val repo = MemoryRepository(dao, FakeGateway(modelId = null))

        val hits = repo.searchForTool("a1", "coffee rex", limit = 10)
        assertEquals(setOf(1, 2), hits.map { it.id }.toSet())

        val single = repo.searchForTool("a1", "coffee", limit = 10)
        assertEquals(listOf(1), single.map { it.id })

        val none = repo.searchForTool("a1", "zzz", limit = 10)
        assertTrue(none.isEmpty())
    }

    @Test
    fun `searchForTool clamps the limit`() = runBlocking {
        val dao = FakeMemoryDAO()
        repeat(30) { i ->
            dao.rows.add(
                MemoryEntity(id = i + 1, assistantId = "a1", content = "note $i", createdAt = 1, updatedAt = 5)
            )
        }
        val repo = MemoryRepository(dao, FakeGateway(modelId = null))

        assertEquals(
            MemoryRepository.SEARCH_TOOL_LIMIT_MAX,
            repo.searchForTool("a1", "note", limit = 99).size,
        )
        assertEquals(1, repo.searchForTool("a1", "note", limit = 0).size)
    }

    @Test
    fun `reconcileExtracted merges a paraphrase into the richer existing row`() = runBlocking {
        val dao = FakeMemoryDAO()
        seed(dao, 1, floatArrayOf(1f, 0f), updatedAt = 1L)
        dao.rows[0] = dao.rows[0].copy(content = "User loves coffee")
        val repo = MemoryRepository(dao, FakeGateway(queryVector = floatArrayOf(1f, 0.1f)))

        val merged = repo.reconcileExtracted("a1", "User really loves coffee and drinks it every morning")

        assertEquals(1, merged.id)
        assertEquals("User really loves coffee and drinks it every morning", merged.content)
        assertEquals(1, dao.rows.size)
    }

    @Test
    fun `reconcileExtracted keeps the existing row when the new text is not richer`() = runBlocking {
        val dao = FakeMemoryDAO()
        seed(dao, 1, floatArrayOf(1f, 0f), updatedAt = 1L)
        dao.rows[0] = dao.rows[0].copy(content = "User loves coffee and drinks it every single morning")
        val repo = MemoryRepository(dao, FakeGateway(queryVector = floatArrayOf(1f, 0.1f)))

        val merged = repo.reconcileExtracted("a1", "User loves coffee")

        assertEquals(1, merged.id)
        assertEquals("User loves coffee and drinks it every single morning", merged.content)
        assertEquals(1, dao.rows.size)
    }

    @Test
    fun `a shorter paraphrase with novel tokens is appended, not dropped`() = runBlocking {
        // dig 03 F21 + audit P1.4.8 - "prefers decaf coffee" carries 2 tokens the stored text lacks AND names the same subject (coffee); a different-subject compound fact would now be rejected.
        val dao = FakeMemoryDAO()
        seed(dao, 1, floatArrayOf(1f, 0f), updatedAt = 1L)
        dao.rows[0] = dao.rows[0].copy(content = "User loves coffee and drinks it every single morning")
        val repo = MemoryRepository(dao, FakeGateway(queryVector = floatArrayOf(1f, 0.1f)))

        val merged = repo.reconcileExtracted("a1", "Prefers decaf coffee")

        assertEquals(1, dao.rows.size)
        assertTrue("novel nuance survives: ${merged.content}", merged.content.contains("Prefers decaf coffee"))
        assertTrue(merged.content.contains("loves coffee"))
    }

    @Test
    fun `a fact about another person neither overwrites nor swallows the owner's fact`() = runBlocking {
        // Longer new text used to REPLACE the stored row (one shared word was anchor enough).
        val dao = FakeMemoryDAO()
        seed(dao, 1, floatArrayOf(1f, 0f), updatedAt = 1L)
        dao.rows[0] = dao.rows[0].copy(content = "User lives in Baku")
        val repo = MemoryRepository(dao, FakeGateway(queryVector = floatArrayOf(1f, 0.05f)))

        repo.reconcileExtracted("a1", "User's sister lives in Baku")

        assertEquals(setOf("User lives in Baku", "User's sister lives in Baku"), dao.rows.map { it.content }.toSet())

        // Shorter new text used to be DROPPED as a duplicate of the stored sentence.
        val dao2 = FakeMemoryDAO()
        seed(dao2, 1, floatArrayOf(1f, 0f), updatedAt = 1L)
        dao2.rows[0] = dao2.rows[0].copy(content = "User's sister lives in Baku and teaches maths")
        val repo2 = MemoryRepository(dao2, FakeGateway(queryVector = floatArrayOf(1f, 0.05f)))

        repo2.reconcileExtracted("a1", "User lives in Baku")

        assertEquals(2, dao2.rows.size)
        assertTrue(dao2.rows.any { it.content == "User lives in Baku" })
    }

    @Test
    fun `reconcileExtracted adds when similarity is below the threshold`() = runBlocking {
        val dao = FakeMemoryDAO()
        seed(dao, 1, floatArrayOf(1f, 0f), updatedAt = 1L)
        val repo = MemoryRepository(dao, FakeGateway(queryVector = floatArrayOf(0f, 1f)))

        repo.reconcileExtracted("a1", "User has a dog named Rex")

        assertEquals(2, dao.rows.size)
    }

    @Test
    fun `reconcileExtracted falls back to the deduped add path without embeddings`() = runBlocking {
        val dao = FakeMemoryDAO()
        val repo = MemoryRepository(dao, FakeGateway(modelId = null))

        repo.reconcileExtracted("a1", "User loves coffee")
        repo.reconcileExtracted("a1", "User loves coffee")

        assertEquals(1, dao.rows.size)
    }

    @Test
    fun `lexical fallback ranks a matching old memory above a newer unrelated one`() = runBlocking {
        val dao = FakeMemoryDAO()
        dao.rows.add(MemoryEntity(id = 1, assistantId = "a1", content = "User loves coffee", createdAt = 1, updatedAt = 1))
        dao.rows.add(MemoryEntity(id = 2, assistantId = "a1", content = "totally unrelated note", createdAt = 9, updatedAt = 9))
        val repo = MemoryRepository(dao, FakeGateway(modelId = null))

        val picked = repo.getMemoriesForInjectionSemantic("a1", "coffee")

        assertEquals(1, picked.first().id)
    }

    @Test
    fun `pinned memories lead injection and survive ranking`() = runBlocking {
        val dao = FakeMemoryDAO()
        dao.rows.add(MemoryEntity(id = 1, assistantId = "a1", content = "User loves coffee", createdAt = 9, updatedAt = 9))
        dao.rows.add(MemoryEntity(id = 2, assistantId = "a1", content = "allergic to peanuts", createdAt = 1, updatedAt = 1, pinned = true))
        val repo = MemoryRepository(dao, FakeGateway(modelId = null))

        val picked = repo.getMemoriesForInjectionSemantic("a1", "coffee")

        assertEquals(2, picked.first().id)
        assertTrue(picked.any { it.id == 1 })
    }

    @Test
    fun `no lexical signal falls back to recency`() = runBlocking {
        val dao = FakeMemoryDAO()
        dao.rows.add(MemoryEntity(id = 1, assistantId = "a1", content = "User loves coffee", createdAt = 1, updatedAt = 1))
        dao.rows.add(MemoryEntity(id = 2, assistantId = "a1", content = "totally unrelated note", createdAt = 9, updatedAt = 9))
        val repo = MemoryRepository(dao, FakeGateway(modelId = null))

        val picked = repo.getMemoriesForInjectionSemantic("a1", "zzzq")

        assertEquals(2, picked.first().id)
    }

    @Test
    fun `consolidateDuplicates merges clusters and keeps the richest row`() = runBlocking {
        val dao = FakeMemoryDAO()
        seed(dao, 1, floatArrayOf(1f, 0f), updatedAt = 1L)
        dao.rows[0] = dao.rows[0].copy(content = "User loves coffee")
        seed(dao, 2, floatArrayOf(1f, 0.01f), updatedAt = 2L)
        dao.rows[1] = dao.rows[1].copy(content = "User really loves coffee and drinks it every morning")
        seed(dao, 3, floatArrayOf(0f, 1f), updatedAt = 3L)
        dao.rows[2] = dao.rows[2].copy(content = "User has a dog")
        val repo = MemoryRepository(dao, FakeGateway(queryVector = floatArrayOf(1f, 0f)))

        val outcome = repo.consolidateDuplicates("a1")

        assertEquals(MemoryConsolidationOutcome.Merged(1), outcome)
        assertEquals(setOf(2, 3), dao.rows.map { it.id }.toSet())
        assertEquals(
            "User really loves coffee and drinks it every morning",
            dao.rows.first { it.id == 2 }.content,
        )
        // The removed duplicate keeps a revision trail (a raw delete dropped it). 2026-10-22
        // ten-lens L04-4 REVERSES the L04-4-era expectation that the whole trail moves onto the
        // survivor: the delete row carries the LOSER's final text, so moving it made the live
        // row's History open with "Delete - User loves coffee" and injected that text as
        // `previous`. The delete stays on the dead id; only real supersessions move.
        assertEquals(1, dao.revisions.size)
        assertEquals(1, dao.revisions.first().memoryId)
        assertEquals("delete", dao.revisions.first().reason)
        assertEquals("User loves coffee", dao.revisions.first().content)
    }

    @Test
    fun `bulk assistant wipe keeps a delete revision per row`() = runBlocking {
        val dao = FakeMemoryDAO()
        dao.rows.add(MemoryEntity(id = 1, assistantId = "a1", content = "note one", createdAt = 1, updatedAt = 2))
        dao.rows.add(MemoryEntity(id = 2, assistantId = "a1", content = "note two", createdAt = 1, updatedAt = 2))
        val repo = MemoryRepository(dao, FakeGateway(modelId = null))

        repo.deleteMemoriesOfAssistant("a1")

        assertEquals(0, dao.rows.size)
        assertEquals(setOf(1, 2), dao.revisions.map { it.memoryId }.toSet())
        assertEquals(listOf("note one", "note two").toSet(), dao.revisions.map { it.content }.toSet())
    }

    @Test
    fun `consolidateDuplicates skips pinned rows and distinguishes empty from unavailable`() = runBlocking {
        val dao = FakeMemoryDAO()
        seed(dao, 1, floatArrayOf(1f, 0f), updatedAt = 1L)
        dao.rows[0] = dao.rows[0].copy(content = "note about coffee", pinned = true)
        seed(dao, 2, floatArrayOf(1f, 0.01f), updatedAt = 2L)
        dao.rows[1] = dao.rows[1].copy(content = "longer note about coffee")
        val repo = MemoryRepository(dao, FakeGateway(queryVector = floatArrayOf(1f, 0f)))

        assertEquals(MemoryConsolidationOutcome.NoCandidates, repo.consolidateDuplicates("a1"))
        assertEquals(2, dao.rows.size)

        val noModel = MemoryRepository(dao, FakeGateway(modelId = null))
        assertEquals(MemoryConsolidationOutcome.Unavailable, noModel.consolidateDuplicates("a1"))
    }

    @Test
    fun `setPinned toggles and respects the scope guard`() = runBlocking {
        val dao = FakeMemoryDAO()
        dao.rows.add(MemoryEntity(id = 1, assistantId = "a1", content = "x", createdAt = 1, updatedAt = 1))
        val repo = MemoryRepository(dao, FakeGateway())

        repo.setPinned(1, true)
        assertEquals(true, dao.rows[0].pinned)
        repo.setPinned(1, false)
        assertEquals(false, dao.rows[0].pinned)

        try {
            repo.setPinned(1, true, scopeId = "other")
            org.junit.Assert.fail("expected scope violation")
        } catch (expected: IllegalArgumentException) {
            // expected - tool-issued pins stay inside the calling pool
        }
    }

    @Test
    fun `writes enqueue an embedding`() = runBlocking {
        val dao = FakeMemoryDAO()
        val gateway = FakeGateway()
        val repo = MemoryRepository(dao, gateway)

        val created = repo.addMemory("a1", "User likes tea")
        repo.updateContent(created.id, "User loves tea")

        assertEquals(2, gateway.enqueued.size)
        assertEquals(created.id to "User likes tea", gateway.enqueued[0])
        assertEquals(created.id to "User loves tea", gateway.enqueued[1])
    }

    @Test
    fun `a key fact outranks an equally relevant newer one`() = runBlocking {
        val dao = FakeMemoryDAO()
        // Row 2 is a little closer to the question; row 1 is the key fact.
        val key = seed(dao, 1, floatArrayOf(0.95f, 0.31f), updatedAt = 1L)
        seed(dao, 2, floatArrayOf(1f, 0f), updatedAt = 2L)
        dao.rows.replaceAll { if (it.id == key.id) it.copy(tags = "importance:high") else it }
        val repo = MemoryRepository(dao, FakeGateway(queryVector = floatArrayOf(1f, 0f)))

        val picked = repo.getMemoriesForInjectionSemantic("a1", "tea?")

        assertEquals(listOf(1, 2), picked.map { it.id })
    }

    @Test
    fun `importance is kept as a system tag beside the owner's tags`() = runBlocking {
        val dao = FakeMemoryDAO()
        seed(dao, 1, floatArrayOf(1f, 0f), updatedAt = 1L)
        dao.rows.replaceAll { it.copy(tags = "kind:fact,travel") }
        val repo = MemoryRepository(dao, null)

        repo.setImportance(1, 3)
        assertEquals("kind:fact,importance:high,travel", dao.rows.single().tags)
        repo.setImportance(1, 2)
        assertEquals("ordinary drops the tag", "kind:fact,travel", dao.rows.single().tags)
    }

    @Test
    fun `a matched fact brings the facts about the same person along`() = runBlocking {
        val dao = FakeMemoryDAO()
        seed(dao, 1, floatArrayOf(1f, 0f), updatedAt = 1L) // "my sister is Sarah": matches the question
        seed(dao, 2, floatArrayOf(0f, 1f), updatedAt = 2L) // "Sarah works as a nurse": shares no word with it
        seed(dao, 3, floatArrayOf(0f, 1f), updatedAt = 3L) // unrelated
        val sarah = dao.insertEntity(
            MemoryEntityRow(assistantId = "a1", name = "Sarah", normalizedName = "sarah", createdAt = 1L, updatedAt = 1L),
        )
        dao.insertEntityLink(MemoryEntityLinkEntity(memoryId = 1, entityId = sarah))
        dao.insertEntityLink(MemoryEntityLinkEntity(memoryId = 2, entityId = sarah))
        val repo = MemoryRepository(dao, FakeGateway(queryVector = floatArrayOf(1f, 0f)))

        val picked = repo.getMemoriesForInjectionSemantic("a1", "what is my sister's job", conversationKey = "hop")

        assertEquals(listOf(1, 2), picked.map { it.id })
        val signal = me.rerere.rikkahub.data.ai.memory.RecallSignalCache.shared.signalFor("hop", 2)
        assertEquals("Sarah", signal?.detail)
    }

    @Test
    fun `extraction is offered facts about someone the message names, not only similar text`() = runBlocking {
        val dao = FakeMemoryDAO()
        seed(dao, 1, floatArrayOf(0f, 1f), updatedAt = 1L) // nothing in common with the new message
        val sarah = dao.insertEntity(
            MemoryEntityRow(assistantId = "a1", name = "Sarah", normalizedName = "sarah", createdAt = 1L, updatedAt = 1L),
        )
        dao.insertEntityLink(MemoryEntityLinkEntity(memoryId = 1, entityId = sarah))
        val repo = MemoryRepository(dao, FakeGateway(queryVector = floatArrayOf(1f, 0f)))

        val offered = repo.extractionCandidates("a1", "Sarah quit nursing and teaches now", 10)

        assertEquals(listOf(1), offered.map { it.id })
    }

    @Test
    fun `a turn that matches nothing by meaning or words injects nothing`() = runBlocking {
        val dao = FakeMemoryDAO()
        seed(dao, 1, floatArrayOf(0f, 1f), updatedAt = 1L)
        seed(dao, 2, floatArrayOf(0f, 1f), updatedAt = 9_999_999L)
        val repo = MemoryRepository(dao, FakeGateway(queryVector = floatArrayOf(1f, 0f)))

        val picked = repo.getMemoriesForInjectionSemantic("a1", "tea?", conversationKey = "off-topic")

        assertEquals("unrelated rows are not filled in", emptyList<Int>(), picked.map { it.id })
    }

    @Test
    fun `stand-in rows served without an embedder are shown but not stamped as used`() = runBlocking {
        val dao = FakeMemoryDAO()
        seed(dao, 1, floatArrayOf(1f, 0f), updatedAt = 1L)
        val repo = MemoryRepository(dao, null)

        val picked = repo.getMemoriesForInjectionSemantic("a1", "tea?", conversationKey = "stand-in")

        assertEquals(listOf(1), picked.map { it.id })
        val signal = me.rerere.rikkahub.data.ai.memory.RecallSignalCache.shared.signalFor("stand-in", 1)
        assertEquals(emptyList<Int>(), me.rerere.rikkahub.data.ai.memory.memoryIdsToStamp(listOf(1)) { signal })
        // A real match, and a row a time window pulled in, are still stamped.
        val matched = me.rerere.rikkahub.data.ai.memory.RecallSignal(
            me.rerere.rikkahub.data.ai.memory.RecallArm.SIMILARITY,
            me.rerere.rikkahub.data.ai.memory.ScoreBucket.STRONG,
        )
        val window = me.rerere.rikkahub.data.ai.memory.RecallSignal(me.rerere.rikkahub.data.ai.memory.RecallArm.RECENT)
        assertEquals(listOf(2, 3), me.rerere.rikkahub.data.ai.memory.memoryIdsToStamp(listOf(2, 3)) { if (it == 2) matched else window })
    }

    @Test
    fun `semantic injection ranks against the query vector`() = runBlocking {
        val dao = FakeMemoryDAO()
        seed(dao, 1, floatArrayOf(1f, 0f), updatedAt = 1L)          // aligned, old
        seed(dao, 2, floatArrayOf(0f, 1f), updatedAt = 9_999_999L)  // orthogonal, fresh
        val gateway = FakeGateway(queryVector = floatArrayOf(1f, 0f))
        val repo = MemoryRepository(dao, gateway)

        val picked = repo.getMemoriesForInjectionSemantic("a1", "tea?")

        assertEquals(1, picked.first().id)
    }

    @Test
    fun `semantic injection falls back to recency without a gateway`() = runBlocking {
        val dao = FakeMemoryDAO()
        seed(dao, 1, floatArrayOf(1f, 0f), updatedAt = 1L)
        seed(dao, 2, floatArrayOf(0f, 1f), updatedAt = 9_999_999L)
        val repo = MemoryRepository(dao, null)

        val picked = repo.getMemoriesForInjectionSemantic("a1", "tea?")

        assertEquals("recency order", 2, picked.first().id)
    }

    @Test
    fun `semantic injection falls back when nothing is embedded yet`() = runBlocking {
        val dao = FakeMemoryDAO()
        dao.rows.add(MemoryEntity(id = 7, assistantId = "a1", content = "raw", createdAt = 5L, updatedAt = 5L))
        val repo = MemoryRepository(dao, FakeGateway())

        val picked = repo.getMemoriesForInjectionSemantic("a1", "tea?")

        assertEquals(listOf(7), picked.map { it.id })
    }

    @Test
    fun `search ranked returns null when the semantic path is unavailable`() = runBlocking {
        val dao = FakeMemoryDAO()
        dao.rows.add(MemoryEntity(id = 7, assistantId = "a1", content = "raw", createdAt = 5L, updatedAt = 5L))

        assertNull(MemoryRepository(dao, null).searchMemoriesRanked("a1", "tea?"))
        assertNull(MemoryRepository(dao, FakeGateway()).searchMemoriesRanked("a1", "tea?"))

        val gateway = FakeGateway(queryVector = null)
        assertNull(MemoryRepository(dao, gateway).searchMemoriesRanked("a1", "tea?"))
    }

    @Test
    fun `backfill delegates to the gateway and defaults to zero without one`() = runBlocking {
        val dao = FakeMemoryDAO()
        assertEquals(0, MemoryRepository(dao, null).backfillEmbeddings())
        assertEquals(5, MemoryRepository(dao, FakeGateway(backfillResult = 5)).backfillEmbeddings())
        assertTrue(dao.rows.isEmpty())
    }

    @Test
    fun `ranking ignores vectors from a different embedding model (05-F1)`() = runBlocking {
        val dao = FakeMemoryDAO()
        // Row 1 aligns with the query but was embedded by the OLD model: its cosine score in
        // the new model's space is meaningless and must not let it outrank a fresh row.
        seed(dao, 1, floatArrayOf(1f, 0f), updatedAt = 1L, model = "old-model")
        seed(dao, 2, floatArrayOf(0f, 1f), updatedAt = 9_999_999_999L, model = "test-model")
        val repo = MemoryRepository(dao, FakeGateway(queryVector = floatArrayOf(1f, 0f)))

        val picked = repo.getMemoriesForInjectionSemantic("a1", "tea?")

        // Row 2 is the only current-model vector and is unrelated to the query, so nothing is
        // served; row 1 must not get in on a cosine from the old model's space.
        assertFalse("stale-space vector must not win on cosine", picked.any { it.id == 1 })
    }

    @Test
    fun `the semantic path falls back to recency when every vector is from a previous model`() = runBlocking {
        val dao = FakeMemoryDAO()
        seed(dao, 1, floatArrayOf(1f, 0f), updatedAt = 1L, model = "old-model")
        seed(dao, 2, floatArrayOf(0f, 1f), updatedAt = 9_999_999_999L, model = "old-model")
        val gateway = FakeGateway(queryVector = floatArrayOf(1f, 0f))
        val repo = MemoryRepository(dao, gateway)

        val picked = repo.getMemoriesForInjectionSemantic("a1", "tea?")

        assertEquals("recency order once no current-model vector exists", 2, picked.first().id)
    }

    @Test
    fun `the backfill query also feeds stale-model rows back for re-embedding`() {
        // deep-10 05-F1 - source pin for the DAO annotation: the query must select rows whose
        // embedding_model differs from the currently resolved one, not just NULL blobs.
        val src = java.io.File("src/main/java/me/rerere/rikkahub/data/db/dao/MemoryDAO.kt").readText().replace("\r\n", "\n")
        assertTrue(
            "backfill must include stale-model rows",
            src.contains("(embedding IS NULL OR embedding_model IS NULL OR embedding_model != :model)"),
        )
    }

    @Test
    fun `recall does not stamp usage - the loop stamps only what it injects (05-F2)`() = runBlocking {
        val dao = FakeMemoryDAO()
        seed(dao, 1, floatArrayOf(1f, 0f), updatedAt = 1L)
        val repo = MemoryRepository(dao, FakeGateway())

        repo.getMemoriesForInjectionSemantic("a1", "tea?")

        assertNull("recall itself must not stamp", dao.rows.first().lastUsedAt)

        repo.markMemoriesUsed(listOf(1))
        assertNotNull("the loop's stamp still works", dao.rows.first().lastUsedAt)

        dao.rows[0] = dao.rows[0].copy(lastUsedAt = null)
        repo.markMemoriesUsed(emptyList())
        assertNull("empty stamp set is a no-op", dao.rows.first().lastUsedAt)
    }

    @Test
    fun `duplicates are only suggested, keeping the newer row, and nothing changes`() = runBlocking {
        val dao = FakeMemoryDAO()
        seed(dao, 1, floatArrayOf(1f, 0f), updatedAt = 5L)
        dao.rows[0] = dao.rows[0].copy(content = "User really loves coffee and drinks it every morning")
        seed(dao, 2, floatArrayOf(1f, 0.01f), updatedAt = 9L)
        dao.rows[1] = dao.rows[1].copy(content = "User loves coffee")
        val repo = MemoryRepository(dao, FakeGateway(queryVector = floatArrayOf(1f, 0f)))

        val suggestion = repo.suggestDuplicates("a1")!!.single()

        // The newer statement is the current one; length no longer decides.
        assertEquals(2, suggestion.keep.id)
        assertEquals(1, suggestion.remove.id)
        assertEquals(setOf(1, 2), dao.rows.map { it.id }.toSet())
        assertTrue(dao.trash.isEmpty())
    }

    @Test
    fun `a merge puts the removed memory in the bin and restore brings it back whole`() = runBlocking {
        val dao = FakeMemoryDAO()
        seed(dao, 1, floatArrayOf(1f, 0f), updatedAt = 5L)
        dao.rows[0] = dao.rows[0].copy(content = "User loves coffee", tags = "food")
        seed(dao, 2, floatArrayOf(1f, 0.01f), updatedAt = 9L)
        dao.rows[1] = dao.rows[1].copy(content = "User really loves coffee and drinks it every morning")
        val repo = MemoryRepository(dao, FakeGateway(queryVector = floatArrayOf(1f, 0f)))

        assertTrue(repo.mergeDuplicate(removeId = 1, keepId = 2, scopeId = "a1"))

        assertEquals(listOf(2), dao.rows.map { it.id })
        val binned = repo.recentlyDeleted("a1").single()
        assertEquals("User loves coffee", binned.content)
        assertEquals("merged", binned.reason)
        assertEquals("food", binned.tags)

        val restored = repo.restoreFromTrash(binned.id)!!

        assertEquals("User loves coffee", restored.content)
        assertEquals("food", dao.rows.first { it.id == restored.id }.tags)
        assertTrue(repo.recentlyDeleted("a1").isEmpty())
    }

    @Test
    fun `a merge refuses rows outside the pool`() = runBlocking {
        val dao = FakeMemoryDAO()
        seed(dao, 1, floatArrayOf(1f, 0f), updatedAt = 5L)
        seed(dao, 2, floatArrayOf(1f, 0f), updatedAt = 9L)
        val repo = MemoryRepository(dao, FakeGateway())

        assertFalse(repo.mergeDuplicate(removeId = 1, keepId = 2, scopeId = "another-assistant"))
        assertEquals(2, dao.rows.size)
    }

    @Test
    fun `every delete lands in the bin and the bin empties after 30 days`() = runBlocking {
        val dao = FakeMemoryDAO()
        dao.rows.add(MemoryEntity(id = 1, assistantId = "a1", content = "allergic to penicillin", pinned = true))
        val repo = MemoryRepository(dao, FakeGateway(modelId = null))

        assertTrue(repo.deleteMemory(1))

        val row = dao.trash.single()
        assertEquals("deleted", row.reason)
        assertTrue(row.pinned)
        assertEquals(0, repo.pruneTrash(nowMs = row.deletedAt + 1))
        assertEquals(1, repo.pruneTrash(nowMs = row.deletedAt + MemoryRepository.TRASH_KEEP_MS + 1))
    }

    @Test
    fun `an archived memory comes back on a strong match by meaning, not a weak one`() = runBlocking {
        val dao = FakeMemoryDAO()
        seed(dao, 1, floatArrayOf(1f, 0f), updatedAt = 1L) // archived, the same meaning as the question
        seed(dao, 2, floatArrayOf(0.4f, 0.9165f), updatedAt = 2L) // archived, only loosely related
        seed(dao, 3, floatArrayOf(0.8f, 0.6f), updatedAt = 3L) // live
        dao.rows.replaceAll { if (it.id != 3) it.copy(tags = "archived") else it }
        val repo = MemoryRepository(dao, FakeGateway(queryVector = floatArrayOf(1f, 0f)))

        val picked = repo.getMemoriesForInjectionSemantic("a1", "tea?", conversationKey = "archive-back")

        assertEquals(listOf(3, 1), picked.map { it.id })
        assertEquals(
            me.rerere.rikkahub.data.ai.memory.RecallArm.SIMILARITY,
            me.rerere.rikkahub.data.ai.memory.RecallSignalCache.shared.signalFor("archive-back", 1)?.arm,
        )
        // Shown in the reply and stamped: it is in use again, so it leaves the archive now.
        repo.markMemoriesUsed(listOf(1))
        assertFalse(me.rerere.rikkahub.data.ai.memory.isArchivedMemory(dao.rows.single { it.id == 1 }.tags))
        assertTrue(me.rerere.rikkahub.data.ai.memory.isArchivedMemory(dao.rows.single { it.id == 2 }.tags))
    }

    @Test
    fun `an archived memory comes back when the message names who it is about`() = runBlocking {
        val dao = FakeMemoryDAO()
        seed(dao, 1, floatArrayOf(0f, 1f), updatedAt = 1L)
        dao.rows.replaceAll { it.copy(content = "Kamran plays the oud", tags = "archived") }
        val kamran = dao.insertEntity(
            MemoryEntityRow(assistantId = "a1", name = "Kamran", normalizedName = "kamran", createdAt = 1L, updatedAt = 1L),
        )
        dao.insertEntityLink(MemoryEntityLinkEntity(memoryId = 1, entityId = kamran))
        val repo = MemoryRepository(dao, FakeGateway(queryVector = floatArrayOf(1f, 0f)))

        val picked = repo.getMemoriesForInjectionSemantic("a1", "what does Kamran play", conversationKey = "archive-name")

        assertEquals(listOf(1), picked.map { it.id })
    }

    @Test
    fun `a turn's own-pool and shared-pool recalls both keep their signals`() = runBlocking {
        val dao = FakeMemoryDAO()
        dao.rows.add(MemoryEntity(id = 1, assistantId = "a1", content = "User plays chess on Sundays", createdAt = 1, updatedAt = 1))
        dao.rows.add(
            MemoryEntity(id = 2, assistantId = MemoryRepository.GLOBAL_MEMORY_ID, content = "User's chess club meets downtown", createdAt = 1, updatedAt = 1),
        )
        val repo = MemoryRepository(dao, FakeGateway(modelId = null))

        // A room member recalls its own pool, then the shared one, for the same turn.
        repo.getMemoriesForInjectionSemantic("a1", "chess tonight?", conversationKey = "room-turn")
        repo.getGlobalMemoriesForInjectionSemantic("chess tonight?", conversationKey = "room-turn")

        assertNotNull(me.rerere.rikkahub.data.ai.memory.RecallSignalCache.shared.signalFor("room-turn", 1))
        assertNotNull(me.rerere.rikkahub.data.ai.memory.RecallSignalCache.shared.signalFor("room-turn", 2))
    }

    @Test
    fun `a lexical match is not lost to a closer cosine row that misses its own bar`() = runBlocking {
        val dao = FakeMemoryDAO()
        // Row 1: 0.90 by meaning, under the 0.93 merge bar.
        seed(dao, 1, floatArrayOf(0.9f, 0.43589f), updatedAt = 1L)
        dao.rows[0] = dao.rows[0].copy(content = "User drinks black coffee at night")
        // Row 2: no vector yet; the same subject by its words (7 of 8 shared).
        dao.rows.add(
            MemoryEntity(
                id = 2, assistantId = "a1", createdAt = 2, updatedAt = 2,
                content = "User drinks green tea, lemon, honey, ginger and mint in the evening from cups",
            ),
        )
        val repo = MemoryRepository(dao, FakeGateway(queryVector = floatArrayOf(1f, 0f)))

        val kept = repo.reconcileExtracted("a1", "User drinks green tea, lemon, honey, ginger and mint daily")

        assertEquals(2, kept.id)
        assertEquals("no duplicate stored", 2, dao.rows.size)
    }

    /** Counts the reads that carry vectors: the whole-pool scan and the by-id reads. */
    private class CountingDao(private val real: MemoryDAO) : MemoryDAO by real {
        var fullScans = 0
        var rankingReads = 0
        var rankingCap = -1
        val vectorReads = mutableListOf<Int>()

        override suspend fun getMemoriesOfAssistant(assistantId: String): List<MemoryEntity> {
            fullScans++
            return real.getMemoriesOfAssistant(assistantId)
        }

        override suspend fun rankingRows(assistantId: String, model: String, cap: Int): List<MemoryEntity> {
            rankingReads++
            rankingCap = cap
            return real.rankingRows(assistantId, model, cap).also { rows -> vectorReads += rows.filter { it.embedding != null }.map { it.id } }
        }

        override suspend fun getByIds(ids: List<Int>): List<MemoryEntity> {
            vectorReads += ids
            return real.getByIds(ids)
        }
    }

    @Test
    fun `per-turn paths read only the vectors they rank with`() = runBlocking {
        val fake = FakeMemoryDAO()
        seed(fake, 1, floatArrayOf(1f, 0f), updatedAt = 1L)
        seed(fake, 2, floatArrayOf(0f, 1f), updatedAt = 2L)
        seed(fake, 3, floatArrayOf(1f, 0f), updatedAt = 3L, model = "old-model")
        fake.rows.replaceAll {
            when (it.id) {
                1 -> it.copy(content = "User drinks green tea", tags = "slot:owner.drink")
                2 -> it.copy(content = "The car is red")
                else -> it.copy(content = "User owns a green bike")
            }
        }
        val dao = CountingDao(fake)
        val repo = MemoryRepository(dao, FakeGateway(queryVector = floatArrayOf(1f, 0f)))

        // The memory list and the slot pass never rank: no vectors at all.
        assertEquals(3, repo.getMemoriesOfAssistant("a1").size)
        repo.markOlderSlotValues("a1", "owner.drink", newId = 99)
        assertEquals(0, dao.fullScans)
        assertTrue(dao.vectorReads.isEmpty())

        // Search by meaning (every turn's extraction offer): one read of the pool, with the current
        // model's vectors only.
        repo.searchMemoriesRanked("a1", "tea")
        assertEquals(1, dao.rankingReads)
        assertEquals("vectors capped like recall", MemoryRepository.RECALL_SCAN_CAP, dao.rankingCap)
        assertEquals(setOf(1, 2), dao.vectorReads.toSet())
        assertEquals(0, dao.fullScans)
        dao.vectorReads.clear()

        // A new fact reads the vectors of the rows that share a word with it, nothing else.
        repo.reconcileExtracted("a1", "User drinks green tea with lemon")
        assertEquals(listOf(1), dao.vectorReads)
        assertEquals(0, dao.fullScans)
    }
}
