package me.rerere.rikkahub.data.repository

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.dao.MemoryDAO
import me.rerere.rikkahub.data.db.entity.MemoryEntity
import me.rerere.rikkahub.data.db.entity.MemoryRevisionEntity
import me.rerere.rikkahub.data.db.entity.MemoryEntityLinkEntity
import me.rerere.rikkahub.data.db.entity.MemoryEntityRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * deep-10 05-F3/F5/F6/F7 - the memory write path: scope checks on tool-issued edits and
 * deletes, blank and oversized rejection, vector invalidation on edit, and duplicate
 * serialization under concurrent writers.
 */
class MemoryRepositoryWritePathTest {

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
                me.rerere.rikkahub.data.db.dao.MemoryDecayRow(it.id, it.pinned, it.usedCount, it.createdAt, it.updatedAt, it.lastUsedAt, it.tags, it.reviewedAt, it.content)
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
    fun `the nightly decay archives old unused rows, keeps the rest, and brings used ones back`() = runBlocking {
        val dao = FakeMemoryDAO()
        val repo = MemoryRepository(dao)
        val now = 1_800_000_000_000L
        val old = now - 120L * 24 * 60 * 60 * 1000
        val stale = repo.addMemory("assistant-a", "old unused fact")
        val pinned = repo.addMemory("assistant-a", "old pinned fact")
        val busy = repo.addMemory("assistant-a", "old but often used fact")
        val profile = repo.addMemory(MemoryRepository.profileScopeOf("assistant-a"), "profile text")
        dao.rows.replaceAll { row ->
            when (row.id) {
                pinned.id -> row.copy(createdAt = old, updatedAt = old, pinned = true)
                busy.id -> row.copy(createdAt = old, updatedAt = old, usedCount = 7)
                else -> row.copy(createdAt = old, updatedAt = old, tags = "kind:fact")
            }
        }
        assertEquals(1 to 0, repo.decayPass(now))
        assertEquals("archived,kind:fact", dao.rows.first { it.id == stale.id }.tags)
        assertEquals("kind:fact", dao.rows.first { it.id == profile.id }.tags)

        // Used again: back from the archive, other tags kept.
        dao.rows.replaceAll { if (it.id == stale.id) it.copy(lastUsedAt = now) else it }
        assertEquals(0 to 1, repo.decayPass(now))
        assertEquals("kind:fact", dao.rows.first { it.id == stale.id }.tags)
    }

    @Test
    fun `a key fact never fades`() = runBlocking {
        val dao = FakeMemoryDAO()
        val repo = MemoryRepository(dao)
        val now = 1_800_000_000_000L
        val old = now - 120L * 24 * 60 * 60 * 1000
        val key = repo.addMemory("assistant-a", "the owner's daughter starts school on 1 September")
        dao.rows.replaceAll { if (it.id == key.id) it.copy(createdAt = old, updatedAt = old, tags = "importance:high") else it }

        assertEquals(0 to 0, repo.decayPass(now))
        assertEquals("importance:high", dao.rows.first { it.id == key.id }.tags)
    }

    @Test
    fun `a health fact never fades, and one already archived comes back`() = runBlocking {
        // R5.1: "allergic to penicillin" is rarely used and must still be known the day it matters.
        val dao = FakeMemoryDAO()
        val repo = MemoryRepository(dao)
        val now = 1_800_000_000_000L
        val old = now - 120L * 24 * 60 * 60 * 1000
        val allergy = repo.addMemory("assistant-a", "Allergic to penicillin")
        val pills = repo.addMemory("assistant-a", "Takes 10 mg of medication every morning")
        dao.rows.replaceAll { row ->
            row.copy(createdAt = old, updatedAt = old, tags = if (row.id == pills.id) "archived,kind:fact" else "kind:fact")
        }

        assertEquals(0 to 1, repo.decayPass(now))
        assertFalse(me.rerere.rikkahub.data.ai.memory.isArchivedMemory(dao.rows.first { it.id == allergy.id }.tags))
        assertFalse(me.rerere.rikkahub.data.ai.memory.isArchivedMemory(dao.rows.first { it.id == pills.id }.tags))
    }

    @Test
    fun `a memory the owner brings back stays out of the archive`() = runBlocking {
        // Taking the archive mark off was all the app could do, and the next night's decay saw the
        // same untouched row and archived it again.
        val dao = FakeMemoryDAO()
        val repo = MemoryRepository(dao)
        val now = 1_800_000_000_000L
        val old = now - 120L * 24 * 60 * 60 * 1000
        val row = repo.addMemory("assistant-a", "an old fact worth keeping")
        dao.rows.replaceAll { it.copy(createdAt = old, updatedAt = old) }
        assertEquals(1 to 0, repo.decayPass(now))

        repo.bringBack(row.id, nowMs = now)

        assertEquals(0 to 0, repo.decayPass(now + 24L * 60 * 60 * 1000))
        assertFalse(me.rerere.rikkahub.data.ai.memory.isArchivedMemory(dao.rows.first { it.id == row.id }.tags))
    }

    @Test
    fun `an archived memory the assistant finds by search comes back`() = runBlocking {
        // A memory_search hit did not count as use, so a memory the assistant still looked up
        // stayed in the archive (and out of the injected Memories) forever.
        val dao = FakeMemoryDAO()
        val repo = MemoryRepository(dao)
        val assistant = kotlin.uuid.Uuid.random()
        val now = System.currentTimeMillis()
        val old = now - 120L * 24 * 60 * 60 * 1000
        repo.addMemory(assistant.toString(), "the wifi password lives in the blue notebook")
        dao.rows.replaceAll { it.copy(createdAt = old, updatedAt = old) }
        assertEquals(1 to 0, repo.decayPass(now))

        val search = me.rerere.rikkahub.data.ai.AppAgentMemory(
            repo,
            me.rerere.rikkahub.data.ai.memory.JournalStore(kotlin.io.path.createTempDirectory().toFile()),
        ).buildTools(kotlinx.serialization.json.Json, assistant, useGlobalMemory = false, conversationId = "c1")
            .single { it.name == "memory_search" }
        val found = search.execute(kotlinx.serialization.json.Json.parseToJsonElement("""{"query":"wifi password"}"""))
        assertTrue(found.toString(), found.toString().contains("blue notebook"))

        assertFalse("found, so used: back from the archive at once", me.rerere.rikkahub.data.ai.memory.isArchivedMemory(dao.rows.single().tags))
        assertEquals("and the night's decay leaves it there", 0 to 0, repo.decayPass(now + 1_000))
    }

    @Test
    fun `the journal is shown only to an assistant with shared memory`() = runBlocking {
        // The journal is written from the shared-memory chats, but every assistant with memory on
        // got it in its prompt, including one whose memory is kept apart.
        val journal = me.rerere.rikkahub.data.ai.memory.JournalStore(kotlin.io.path.createTempDirectory().toFile())
        journal.saveEpisode(
            me.rerere.rikkahub.data.ai.memory.DayEpisode(
                date = java.time.LocalDate.now().minusDays(1).toString(),
                summary = "You planned the Lisbon trip.",
            ),
        )
        val memory = me.rerere.rikkahub.data.ai.AppAgentMemory(MemoryRepository(FakeMemoryDAO()), journal)
        val assistant = kotlin.uuid.Uuid.random()

        val shared = memory.prompt(assistant, useGlobalMemory = true, memories = emptyList(), contextTokens = null)
        val apart = memory.prompt(assistant, useGlobalMemory = false, memories = emptyList(), contextTokens = null)

        assertTrue(shared.text, shared.text.contains("Lisbon"))
        assertFalse(apart.text, apart.text.contains("Lisbon"))
    }

    @Test
    fun `a row with no dates is never archived`() = runBlocking {
        // Memories written before created_at existed carry NULL dates; they are not ancient.
        val dao = FakeMemoryDAO()
        val repo = MemoryRepository(dao)
        val now = 1_800_000_000_000L
        val legacy = repo.addMemory("assistant-a", "an early memory with no dates")
        dao.rows.replaceAll { it.copy(createdAt = null, updatedAt = null, lastUsedAt = null) }

        assertEquals(0 to 0, repo.decayPass(now))
        assertEquals(null, dao.rows.first { it.id == legacy.id }.tags)
    }

    @Test
    fun `a dateless row the old rule archived comes back`() = runBlocking {
        val dao = FakeMemoryDAO()
        val repo = MemoryRepository(dao)
        val now = 1_800_000_000_000L
        val legacy = repo.addMemory("assistant-a", "an early memory with no dates")
        dao.rows.replaceAll {
            it.copy(createdAt = null, updatedAt = null, lastUsedAt = null, tags = "archived,family")
        }

        assertEquals(0 to 1, repo.decayPass(now))
        assertEquals("family", dao.rows.first { it.id == legacy.id }.tags)
    }

    @Test
    fun `a row the owner reviewed recently does not fade`() = runBlocking {
        val dao = FakeMemoryDAO()
        val repo = MemoryRepository(dao)
        val now = 1_800_000_000_000L
        val old = now - 120L * 24 * 60 * 60 * 1000
        val kept = repo.addMemory("assistant-a", "reviewed and kept")
        dao.rows.replaceAll { it.copy(createdAt = old, updatedAt = old, lastUsedAt = 0L, reviewedAt = now - 1_000L) }

        assertEquals(0 to 0, repo.decayPass(now))
        assertEquals(null, dao.rows.first { it.id == kept.id }.tags)
    }

    @Test
    fun `archiving keeps all five of the owner's tags`() = runBlocking {
        val dao = FakeMemoryDAO()
        val repo = MemoryRepository(dao)
        val row = repo.addMemory("assistant-a", "User's sister is Nigar")
        repo.setTags(row.id, listOf("family", "aa", "bb", "cc", "dd"))
        repo.setKind(row.id, "person")
        repo.setArchived(row.id, true)
        assertEquals("archived,kind:person,family,aa,bb,cc,dd", dao.rows.single().tags)
    }

    @Test
    fun `a kind tag goes first and replaces the old kind`() = runBlocking {
        val dao = FakeMemoryDAO()
        val repo = MemoryRepository(dao)
        val row = repo.addMemory("assistant-a", "User's sister is Nigar")
        repo.setTags(row.id, listOf("family", "a", "bb", "cc", "dd", "ee"))
        repo.setKind(row.id, "fact")
        repo.setKind(row.id, "person")
        // The kind is a system tag: it never pushes one of the owner's five tags out.
        assertEquals("kind:person,family,bb,cc,dd,ee", dao.rows.single().tags)
    }

    @Test
    fun `edit outside the calling scope is refused`() = runBlocking {
        val dao = FakeMemoryDAO()
        val repo = MemoryRepository(dao)
        val row = repo.addMemory("assistant-a", "keep me")

        try {
            repo.updateContent(row.id, "hacked", scopeId = "assistant-b")
            fail("cross-scope edit must be refused")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("outside this scope"))
        }
        assertEquals("keep me", dao.rows.single().content)
    }

    @Test
    fun `delete outside the calling scope is refused`() = runBlocking {
        val dao = FakeMemoryDAO()
        val repo = MemoryRepository(dao)
        val row = repo.addMemory(MemoryRepository.GLOBAL_MEMORY_ID, "global row")

        try {
            repo.deleteMemory(row.id, scopeId = "assistant-a")
            fail("cross-scope delete must be refused")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("outside this scope"))
        }
        assertEquals(1, dao.rows.size)
        // Same scope still works.
        repo.deleteMemory(row.id, scopeId = MemoryRepository.GLOBAL_MEMORY_ID)
        assertTrue(dao.rows.isEmpty())
    }

    @Test
    fun `blank content is rejected on add and edit`() = runBlocking {
        val dao = FakeMemoryDAO()
        val repo = MemoryRepository(dao)
        try {
            repo.addMemory("assistant-a", "   ")
            fail("blank add must be refused")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("not be blank"))
        }
        val row = repo.addMemory("assistant-a", "real")
        try {
            repo.updateContent(row.id, "")
            fail("blank edit must be refused")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("not be blank"))
        }
        assertEquals("real", dao.rows.single().content)
    }

    @Test
    fun `content is capped at the write sites`() = runBlocking {
        val dao = FakeMemoryDAO()
        val repo = MemoryRepository(dao)
        val row = repo.addMemory("assistant-a", "x".repeat(5_000))
        assertEquals(MemoryRepository.MAX_MEMORY_CONTENT_CHARS, dao.rows.single().content.length)
        val edited = repo.updateContent(row.id, "y".repeat(5_000))
        assertEquals(MemoryRepository.MAX_MEMORY_CONTENT_CHARS, edited.content.length)
    }

    @Test
    fun `the profile row keeps its own larger cap and is cut at a sentence end`() = runBlocking {
        // 2026-11-25 - the profile was cut mid-sentence at 900; it now holds up to
        // USER_PROFILE_MAX_CHARS (above the 2,000 a plain memory may hold).
        val dao = FakeMemoryDAO()
        val repo = MemoryRepository(dao)
        val fits = "He likes tea. ".repeat(160).trim()
        assertTrue(fits.length > MemoryRepository.MAX_MEMORY_CONTENT_CHARS)
        assertEquals(fits, repo.setUserProfile("assistant-a", fits)!!.content)
        assertEquals(fits, dao.rows.single().content)

        val long = "He likes tea. ".repeat(250)
        val stored = repo.setUserProfile("assistant-a", long)!!.content
        assertTrue("cut at a sentence end: …${stored.takeLast(12)}", stored.endsWith("tea. …"))
        assertTrue(stored.length <= me.rerere.rikkahub.data.ai.USER_PROFILE_MAX_CHARS)
        assertEquals(stored, dao.rows.single().content)
    }

    @Test
    fun `a profile restored from the bin keeps its own cap and whole sentences`() = runBlocking {
        val dao = FakeMemoryDAO()
        val repo = MemoryRepository(dao)
        val scope = MemoryRepository.profileScopeOf("assistant-a")
        val fits = "He likes tea. ".repeat(160).trim()
        repo.restoreDeleted(scope, me.rerere.rikkahub.data.model.AssistantMemory(id = 90, content = fits))
        assertEquals("not cut at the plain-memory 2,000", fits, dao.rows.single().content)

        dao.rows.clear()
        repo.restoreDeleted(scope, me.rerere.rikkahub.data.model.AssistantMemory(id = 91, content = "He likes tea. ".repeat(250).trim()))
        val stored = dao.rows.single().content
        assertTrue("cut at a sentence end: …${stored.takeLast(12)}", stored.endsWith("tea. …"))
        assertTrue(stored.length <= me.rerere.rikkahub.data.ai.USER_PROFILE_MAX_CHARS)

        dao.rows.clear()
        repo.restoreDeleted("assistant-a", me.rerere.rikkahub.data.model.AssistantMemory(id = 92, content = "x".repeat(5_000)))
        assertEquals("a plain memory keeps its cap", MemoryRepository.MAX_MEMORY_CONTENT_CHARS, dao.rows.single().content.length)
    }

    @Test
    fun `edit drops the stored vector so the backfill can repair it`() = runBlocking {
        val dao = FakeMemoryDAO()
        val repo = MemoryRepository(dao)
        val row = repo.addMemory("assistant-a", "old text")
        dao.updateEmbedding(row.id, byteArrayOf(1, 2, 3), "test-model")

        repo.updateContent(row.id, "new text")

        assertNull("the pre-edit vector must not survive the edit", dao.rows.single().embedding)
        assertNull(dao.rows.single().embeddingModel)
    }

    @Test
    fun `concurrent adds of the same content insert one row`() = runBlocking {
        // deep-10 05-F6 - findDuplicate + insert used to race; the per-repository mutex
        // makes the loser see the winner's row.
        val dao = FakeMemoryDAO()
        val repo = MemoryRepository(dao)
        val results = (1..8).map {
            async(Dispatchers.Default) { repo.addMemory("assistant-a", "same content") }
        }.awaitAll()
        assertEquals("all writers must observe the same record", 1, results.map { it.id }.toSet().size)
        assertEquals(1, dao.rows.size)
    }

    @Test
    fun `tool write paths pin the scope and the schema declares the cap`() {
        val loop = java.io.File("src/main/java/me/rerere/rikkahub/data/ai/AppAgentMemory.kt").readText().replace("\r\n", "\n")
        assertTrue(loop.contains("memoryRepo.updateContent(id, content, scope)"))
        assertTrue(loop.contains("memoryRepo.deleteMemory(id, scope)"))
        // deep-10 10-F14 - the dead ChatToolFactory.createTools() copy was removed; the
        // live tool write path is GenerationLoop (pinned above).
        val tools = java.io.File("src/main/java/me/rerere/rikkahub/data/ai/tools/MemoryTools.kt").readText().replace("\r\n", "\n")
        assertTrue(tools.contains("put(\"maxLength\", MemoryRepository.MAX_MEMORY_CONTENT_CHARS)"))
        val vm = java.io.File("src/main/java/me/rerere/rikkahub/ui/pages/assistant/detail/AssistantDetailVM.kt").readText().replace("\r\n", "\n")
        assertTrue("add-memory must target the VIEWED pool", vm.contains("if (effectiveScopeIsGlobal.first())"))
    }

    // ---- Memory SOTA program - revision trail on the write path ----

    @Test
    fun `update writes the replaced text as a revision with its reason`() = runBlocking {
        val dao = FakeMemoryDAO()
        val repo = MemoryRepository(dao)
        val id = repo.addMemory("assistant-a", "User lives in Baku").id
        dao.rows[0] = dao.rows[0].copy(updatedAt = 111L)

        repo.updateContent(id, "User moved to Berlin", reason = "conflict")

        val revisions = dao.revisionsFor(id)
        assertEquals(1, revisions.size)
        assertEquals("User lives in Baku", revisions[0].content)
        assertEquals("conflict", revisions[0].reason)
        assertEquals(111L, revisions[0].validFrom)
        assertTrue(revisions[0].validTo > 0)
    }

    @Test
    fun `unknown revision reasons coerce to edit`() = runBlocking {
        val dao = FakeMemoryDAO()
        val repo = MemoryRepository(dao)
        val id = repo.addMemory("assistant-a", "first").id

        repo.updateContent(id, "second", reason = "bogus")

        assertEquals("edit", dao.revisionsFor(id).single().reason)
    }

    @Test
    fun `delete preserves the final text as a delete revision`() = runBlocking {
        val dao = FakeMemoryDAO()
        val repo = MemoryRepository(dao)
        val id = repo.addMemory("assistant-a", "note to keep").id

        repo.deleteMemory(id)

        assertTrue(dao.rows.isEmpty())
        val revision = dao.revisionsFor(id).single()
        assertEquals("delete", revision.reason)
        assertEquals("note to keep", revision.content)
    }

    @Test
    fun `restoreRevision chains the current text away and makes the old text current`() = runBlocking {
        val dao = FakeMemoryDAO()
        val repo = MemoryRepository(dao)
        val id = repo.addMemory("assistant-a", "v1").id
        repo.updateContent(id, "v2", reason = "update")
        val v1 = dao.revisionsFor(id).first { it.content == "v1" }

        repo.restoreRevision(id, v1.id)

        assertEquals("v1", dao.rows.single().content)
        val trail = dao.revisionsFor(id)
        assertTrue(trail.any { it.content == "v2" && it.reason == "restore" })
    }

    // ---- Memory SOTA program - entities + tags (v41) ----

    @Test
    fun `attachEntities is idempotent and normalizes names`() = runBlocking {
        val dao = FakeMemoryDAO()
        val repo = MemoryRepository(dao)
        val id = repo.addMemory("assistant-a", "User's sister Sarah lives in Berlin").id

        repo.attachEntities(id, "assistant-a", listOf("Sarah", "  sarah ", "Berlin"))

        assertEquals("first spelling kept, case-duplicate collapsed", 2, dao.entities.size)
        assertEquals(2, dao.entityLinks.size)

        repo.attachEntities(id, "assistant-a", listOf("Sarah"))
        assertEquals(2, dao.entities.size)
        assertEquals("re-link is a no-op", 2, dao.entityLinks.size)
    }

    @Test
    fun `undo delete restores the row and reattaches its trail`() = runBlocking {
        val dao = FakeMemoryDAO()
        val repo = MemoryRepository(dao)
        val original = repo.addMemory("assistant-a", "User moved to Berlin")
        repo.updateContent(original.id, "User moved to Berlin (confirmed)", reason = "update")
        repo.deleteMemory(original.id)
        assertTrue(dao.rows.isEmpty())

        val restored = repo.restoreDeleted("assistant-a", original.copy(tags = "life"))

        assertEquals(1, dao.rows.size)
        assertEquals("life", dao.rows.single().tags)
        val trail = dao.revisionsFor(restored.id)
        assertEquals("trail moved to the new id", 2, trail.size)
        assertTrue(trail.any { it.reason == "delete" })
        assertTrue(trail.any { it.reason == "update" })
    }

    @Test
    fun `tags normalize, cap at five, and merge as a union`() = runBlocking {
        val dao = FakeMemoryDAO()
        val repo = MemoryRepository(dao)
        val id = repo.addMemory("assistant-a", "note").id

        repo.setTags(id, listOf(" Work ", "work", "TRAVEL", "a", "b", "extra1", "extra2"))
        assertEquals("work,travel,extra1,extra2", dao.rows.single().tags)

        val id2 = repo.addMemory("assistant-a", "note2").id
        repo.mergeTags(id2, listOf("Work"))
        repo.mergeTags(id2, listOf("travel", "Work"))
        assertEquals("work,travel", dao.rows.first { it.id == id2 }.tags)
    }

    @Test
    fun `recentSupersessions reports the newest revision per memory within the window`() = runBlocking {
        val dao = FakeMemoryDAO()
        val repo = MemoryRepository(dao)
        val id = repo.addMemory("assistant-a", "a").id
        repo.updateContent(id, "b", reason = "update")
        repo.updateContent(id, "c", reason = "conflict")

        val recent = repo.recentSupersessions(listOf(id), sinceMs = 1L)
        assertEquals("b", recent[id]?.previousContent)
        assertEquals("conflict", recent[id]?.reason)

        assertTrue(repo.recentSupersessions(listOf(id), sinceMs = Long.MAX_VALUE).isEmpty())
        assertTrue(repo.recentSupersessions(emptyList(), sinceMs = 1L).isEmpty())
    }
}
