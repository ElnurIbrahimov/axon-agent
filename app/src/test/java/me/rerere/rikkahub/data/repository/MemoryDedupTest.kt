package me.rerere.rikkahub.data.repository

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.dao.MemoryDAO
import me.rerere.rikkahub.data.db.entity.MemoryEntity
import me.rerere.rikkahub.data.db.entity.MemoryRevisionEntity
import me.rerere.rikkahub.data.db.entity.MemoryEntityLinkEntity
import me.rerere.rikkahub.data.db.entity.MemoryEntityRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 9.5 - exact normalized duplicates are rejected; near-duplicates pass.
 * Phase 9.1 - inserts stamp createdAt/updatedAt (and the optional source conversation).
 */
class MemoryDedupTest {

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


    @Test
    fun `exact normalized duplicate is rejected and returns the existing record`() = runBlocking {
        val dao = FakeMemoryDAO()
        val repo = MemoryRepository(dao)

        val first = repo.addMemory("a1", "User likes tea")
        val second = repo.addMemory("a1", "  user   LIKES  tea ")

        assertEquals("same id returned", first.id, second.id)
        assertEquals("no second row", 1, dao.rows.size)
    }

    @Test
    fun `near-duplicate with different wording inserts`() = runBlocking {
        val dao = FakeMemoryDAO()
        val repo = MemoryRepository(dao)

        val first = repo.addMemory("a1", "User likes tea")
        val second = repo.addMemory("a1", "User likes tea.")

        assertNotEquals(first.id, second.id)
        assertEquals(2, dao.rows.size)
    }

    @Test
    fun `dedup is scoped per assistant`() = runBlocking {
        val dao = FakeMemoryDAO()
        val repo = MemoryRepository(dao)

        repo.addMemory("a1", "User likes tea")
        repo.addMemory("a2", "User likes tea")

        assertEquals(2, dao.rows.size)
    }

    @Test
    fun `insert stamps timestamps and source conversation`() = runBlocking {
        val dao = FakeMemoryDAO()
        val repo = MemoryRepository(dao)

        val memory = repo.addMemory("a1", "User likes tea", sourceConversationId = "conv-9")

        val row = dao.rows.single()
        assertTrue("createdAt stamped", (row.createdAt ?: 0L) > 0L)
        assertTrue("updatedAt stamped", (row.updatedAt ?: 0L) > 0L)
        assertEquals("conv-9", row.sourceConversationId)
        assertEquals("conv-9", memory.sourceConversationId)
    }

    @Test
    fun `updateContent bumps updatedAt`() = runBlocking {
        val dao = FakeMemoryDAO()
        val repo = MemoryRepository(dao)
        val created = repo.addMemory("a1", "first")

        repo.updateContent(created.id, "second")

        val row = dao.rows.single()
        assertTrue("updatedAt >= createdAt", (row.updatedAt ?: 0L) >= (row.createdAt ?: 0L))
        assertEquals("second", row.content)
    }
}
