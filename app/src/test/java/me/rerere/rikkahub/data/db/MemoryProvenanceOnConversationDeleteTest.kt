package me.rerere.rikkahub.data.db

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.entity.MemoryEntity
import me.rerere.rikkahub.data.db.entity.MemoryRevisionEntity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * audit-2026-10-23 2.6 - deleting a conversation purged four conversation-referencing tables but
 * not the memory provenance columns, even though EPHEMERAL_SCRUB_TARGETS already treats
 * memoryentity.source_conversation_id and memory_revision.source_conversation_id as
 * conversation-referencing. The facts themselves are meant to survive the chat (and incognito
 * conversations never produce them), so the fix clears the POINTER, not the memory: a provenance
 * link that names a deleted conversation is a dangling reference, and the next backup archived
 * it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MemoryProvenanceOnConversationDeleteTest {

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

    @Test
    fun `clearing provenance keeps the fact and drops the pointer`() = runBlocking<Unit> {
        val dao = db.memoryDao()
        dao.insertMemory(
            MemoryEntity(
                id = 1,
                assistantId = "a1",
                content = "prefers dark mode",
                sourceConversationId = "conv-gone",
            ),
        )
        dao.insertRevision(
            MemoryRevisionEntity(
                memoryId = 1,
                content = "prefers light mode",
                validTo = 2L,
                reason = "edit",
                sourceConversationId = "conv-gone",
                createdAt = 2L,
            ),
        )

        assertEquals(1, dao.clearSourceConversation("conv-gone"))
        assertEquals(1, dao.clearRevisionSourceConversation("conv-gone"))

        val memory = dao.getMemoryById(1)!!
        assertEquals("the fact itself must survive the conversation", "prefers dark mode", memory.content)
        assertNull("but its provenance must not name a deleted conversation", memory.sourceConversationId)
        assertNull(
            "the revision ledger's provenance goes too",
            dao.revisionsFor(1).single().sourceConversationId,
        )
    }

    @Test
    fun `only the deleted conversation's provenance is cleared`() = runBlocking<Unit> {
        val dao = db.memoryDao()
        dao.insertMemory(MemoryEntity(id = 1, assistantId = "a1", content = "a", sourceConversationId = "conv-gone"))
        dao.insertMemory(MemoryEntity(id = 2, assistantId = "a1", content = "b", sourceConversationId = "conv-alive"))

        dao.clearSourceConversation("conv-gone")

        assertNull(dao.getMemoryById(1)!!.sourceConversationId)
        assertEquals("conv-alive", dao.getMemoryById(2)!!.sourceConversationId)
    }
}
