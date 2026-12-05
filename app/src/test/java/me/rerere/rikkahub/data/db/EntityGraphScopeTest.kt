package me.rerere.rikkahub.data.db

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.entity.MemoryEntity
import me.rerere.rikkahub.data.db.entity.MemoryEntityLinkEntity
import me.rerere.rikkahub.data.db.entity.MemoryEntityRow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * audit-2026-10-23 4.1 - `entitiesForMemory(memoryId)` joined only `memory_entity_link`, so a single
 * mismatched link (a memory of assistant A pointing at an entity of assistant B) surfaced B's
 * entity into A's prompt - and fed it to the used_count stamp. Isolation rested on every caller
 * remembering to filter.
 *
 * Real in-memory Room: the guard is a SQL predicate, so the test has to exercise the query.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class EntityGraphScopeTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun memory(id: Int, assistantId: String) = MemoryEntity(
        id = id,
        assistantId = assistantId,
        content = "fact $id",
        sourceConversationId = null,
        createdAt = 1L,
        lastUsedAt = 0L,
        usedCount = 0,
        pinned = false,
    )

    private fun entity(id: Long, assistantId: String, name: String) = MemoryEntityRow(
        id = id,
        assistantId = assistantId,
        name = name,
        normalizedName = name.lowercase(),
        createdAt = 1L,
        updatedAt = 1L,
    )

    @Test
    fun `a matching link is returned`() = runBlocking {
        val dao = db.memoryDao()
        dao.insertMemory(memory(1, "assistant-a"))
        dao.insertEntity(entity(10, "assistant-a", "Nigar"))
        dao.insertEntityLink(MemoryEntityLinkEntity(memoryId = 1, entityId = 10))

        val names = dao.entitiesForMemory(1).map { it.name }
        assertEquals(listOf("Nigar"), names)
    }

    @Test
    fun `a link that crosses assistants leaks nothing`() = runBlocking {
        val dao = db.memoryDao()
        dao.insertMemory(memory(1, "assistant-a"))
        // The entity belongs to a DIFFERENT assistant; the link is the mismatched row.
        dao.insertEntity(entity(11, "assistant-b", "B's secret"))
        dao.insertEntityLink(MemoryEntityLinkEntity(memoryId = 1, entityId = 11))

        assertTrue(
            "another assistant's entity must not surface",
            dao.entitiesForMemory(1).isEmpty(),
        )
    }

    @Test
    fun `the owning assistant of a memory is readable`() = runBlocking {
        val dao = db.memoryDao()
        dao.insertMemory(memory(2, "assistant-a"))
        assertEquals("assistant-a", dao.assistantIdOfMemory(2))
    }

    @Test
    fun `an unknown memory has no owner`() = runBlocking {
        assertEquals(null, db.memoryDao().assistantIdOfMemory(999))
    }
}
