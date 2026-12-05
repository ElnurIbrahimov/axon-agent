package me.rerere.rikkahub.data.repository

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.MemoryEntity
import me.rerere.rikkahub.data.db.entity.MemoryEntityLinkEntity
import me.rerere.rikkahub.data.db.entity.MemoryEntityRow
import me.rerere.rikkahub.data.db.entity.MemoryRevisionEntity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * audit-2026-10-23 2.2 - resolveConflict updated the survivor, deleted the loser, and then
 * re-pointed the loser's WHOLE revision trail - including the `delete` revision that
 * deleteMemoryLocked had just written to preserve the loser's final text - at the survivor.
 * MemoryDetailSheet offers Restore on every revision it lists, so one tap wrote the deleted
 * fact into the live row. consolidateDuplicates had already been fixed to keep the delete row
 * on the dead id (reassignNonDeleteRevisions); resolveConflict was missed.
 *
 * Real Room, in-memory: the guarantee is a pair of DAO queries plus the ordering inside one
 * transaction, so a fake DAO would prove nothing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MemoryConflictRevisionRobolectricTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            AppDatabase::class.java,
        )
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun revision(memoryId: Int, content: String, reason: String, at: Long) =
        MemoryRevisionEntity(
            memoryId = memoryId,
            content = content,
            validFrom = at - 1,
            validTo = at,
            reason = reason,
            createdAt = at,
        )

    @Test
    fun `the loser's delete revision stays on the dead id`() = runBlocking<Unit> {
        val dao = db.memoryDao()
        val repo = MemoryRepository(dao, database = db)

        val survivorId = 1
        val sourceId = 2
        dao.insertMemory(MemoryEntity(id = survivorId, assistantId = "a1", content = "lives in Baku"))
        dao.insertMemory(MemoryEntity(id = sourceId, assistantId = "a1", content = "lives in Moscow"))
        // A real (non-delete) revision on the loser, which SHOULD follow the merge.
        dao.insertRevision(revision(sourceId, "lives in Tbilisi", reason = "edit", at = 10))

        val resolved = repo.resolveConflict(survivorId, sourceId, newContent = "lives in Baku")
        assertTrue("the conflict resolved", resolved)

        assertNull("the loser row is gone", dao.getMemoryById(sourceId))
        assertEquals("lives in Baku", dao.getMemoryById(survivorId)!!.content)

        val survivorRevisions = dao.revisionsFor(survivorId)
        assertFalse(
            "no delete revision may be attached to the survivor - History would offer Restore on it",
            survivorRevisions.any { it.reason == "delete" },
        )
        assertTrue(
            "the loser's ordinary revision history still moves to the survivor",
            survivorRevisions.any { it.reason == "edit" && it.content == "lives in Tbilisi" },
        )
        assertTrue(
            "the delete revision stays on the dead id, as consolidateDuplicates already does",
            dao.revisionsFor(sourceId).any { it.reason == "delete" },
        )
    }

    @Test
    fun `merging a duplicate moves its entity links to the kept row`() = runBlocking<Unit> {
        val dao = db.memoryDao()
        val repo = MemoryRepository(dao, database = db)
        dao.insertMemory(MemoryEntity(id = 1, assistantId = "a1", content = "User's sister works as a nurse"))
        dao.insertMemory(MemoryEntity(id = 2, assistantId = "a1", content = "Sarah is a nurse"))
        val sarah = dao.insertEntity(
            MemoryEntityRow(assistantId = "a1", name = "Sarah", normalizedName = "sarah", createdAt = 1, updatedAt = 1),
        )
        dao.insertEntityLink(MemoryEntityLinkEntity(memoryId = 2, entityId = sarah))

        assertTrue(repo.mergeDuplicate(removeId = 2, keepId = 1, scopeId = "a1"))

        assertNull(dao.getMemoryById(2))
        assertEquals("\"what does Sarah do?\" still reaches the kept row", listOf(sarah), dao.entityIdsForMemory(1))
        // The bin keeps the link too, so undoing the merge brings it back with the row.
        assertEquals("$sarah", dao.trashFor(listOf("a1")).single { it.originalId == 2 }.entityIds)
    }

    @Test
    fun `a memory gone from the bin leaves no revisions`() = runBlocking<Unit> {
        val dao = db.memoryDao()
        val repo = MemoryRepository(dao, database = db)
        dao.insertMemory(MemoryEntity(id = 1, assistantId = "a1", content = "User lives in Baku"))
        dao.insertMemory(MemoryEntity(id = 2, assistantId = "a1", content = "User's doctor is Dr. Aliyev"))
        dao.insertMemory(MemoryEntity(id = 3, assistantId = "a1", content = "User takes sertraline"))
        listOf(1, 2, 3).forEach { dao.insertRevision(revision(it, "earlier text $it", reason = "edit", at = 10)) }
        assertTrue(repo.deleteMemory(2))
        assertTrue(repo.deleteMemory(3))
        // The bin empties for #3 only.
        dao.deleteTrash(dao.trashFor(listOf("a1")).single { it.originalId == 3 }.id)

        repo.pruneRevisionOrphans()

        assertTrue("the deleted text is gone for good", dao.revisionsFor(3).isEmpty())
        assertFalse("a row still in the bin keeps its revisions", dao.revisionsFor(2).isEmpty())
        assertFalse("a live row keeps its revisions", dao.revisionsFor(1).isEmpty())
    }

    @Test
    fun `a fact replaced by a conflict and then restored from the bin keeps its links`() = runBlocking<Unit> {
        val dao = db.memoryDao()
        val repo = MemoryRepository(dao, database = db)
        dao.insertMemory(MemoryEntity(id = 1, assistantId = "a1", content = "Sarah lives in Baku"))
        dao.insertMemory(MemoryEntity(id = 2, assistantId = "a1", content = "Sarah lives in Ganja"))
        val sarah = dao.insertEntity(
            MemoryEntityRow(assistantId = "a1", name = "Sarah", normalizedName = "sarah", createdAt = 1, updatedAt = 1),
        )
        dao.insertEntityLink(MemoryEntityLinkEntity(memoryId = 2, entityId = sarah))

        assertTrue(repo.resolveConflict(survivorId = 1, sourceId = 2, newContent = "Sarah lives in Baku"))

        assertEquals("the kept row speaks for Sarah now", listOf(sarah), dao.entityIdsForMemory(1))
        val binned = dao.trashFor(listOf("a1")).single { it.originalId == 2 }
        assertEquals("the bin keeps the replaced fact's link", "$sarah", binned.entityIds)
        val restored = repo.restoreFromTrash(binned.id)!!
        assertEquals(listOf(sarah), dao.entityIdsForMemory(restored.id))
    }
}
