package me.rerere.rikkahub.ui.pages.chat

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.ai.memory.userTags
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.repository.MemoryRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.uuid.Uuid

/**
 * A deleted assistant's private memories wait in "Recently deleted" under its id, which no memory
 * page lists: the chat bin lists them next to its chats, and Restore brings them back.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DeletedAssistantMemoriesTest {

    private lateinit var db: AppDatabase
    private lateinit var repo: MemoryRepository
    private val dead = Uuid.random().toString()
    private val live = Uuid.random().toString()

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = MemoryRepository(db.memoryDao(), database = db)
    }

    @After
    fun tearDown() = db.close()

    private suspend fun deleteAssistantWithMemories() {
        repo.addMemory(dead, "User's cat is called Mochi")
        repo.addMemory(dead, "User plays the oud on Fridays")
        repo.setUserProfile(dead, "The user has a cat and plays the oud.")
        repo.addMemory(live, "User likes green tea")
        // What AssistantDeletion.finish does with an assistant's memories.
        repo.deleteMemoriesOfAssistant(dead)
    }

    @Test
    fun `a deleted assistant's memories are listed, and come back into the shared pool with a note`() = runBlocking {
        deleteAssistantWithMemories()

        val bins = repo.deletedAssistantPoolsInBin(setOf(live))
        assertEquals(listOf(dead), bins.map { it.assistantId })
        assertEquals("its profile row is not counted", 2, bins.single().count)

        val into = deletedAssistantMemoryTarget(dead, setOf(live))
        assertEquals(MemoryRepository.GLOBAL_MEMORY_ID, into)
        assertEquals(2, repo.restorePoolFromBin(dead, into, note = deletedAssistantNote("Lena")))

        val shared = repo.getMemoriesOfAssistant(MemoryRepository.GLOBAL_MEMORY_ID)
        assertEquals(setOf("User's cat is called Mochi", "User plays the oud on Fridays"), shared.map { it.content }.toSet())
        assertTrue(shared.all { "from lena" in userTags(it.tags) })
        assertTrue("nothing is left to list", repo.deletedAssistantPoolsInBin(setOf(live)).isEmpty())
        // The shared pool keeps its own "About the user": the dead assistant's stays in the bin.
        assertNull(repo.getUserProfile(MemoryRepository.GLOBAL_MEMORY_ID))
    }

    @Test
    fun `an assistant listed again gets its memories and its profile back in its own pool`() = runBlocking {
        deleteAssistantWithMemories()

        val into = deletedAssistantMemoryTarget(dead, setOf(live, dead))
        assertEquals(dead, into)
        assertEquals(2, repo.restorePoolFromBin(dead, into, note = deletedAssistantNote(null)))

        val own = repo.getMemoriesOfAssistant(dead)
        assertEquals(2, own.size)
        assertTrue("no note in its own pool", own.none { "deleted assistant" in userTags(it.tags) })
        // The oud memory says all of that profile, which must not bring it back a second time.
        assertEquals(
            listOf("The user has a cat and plays the oud."),
            db.memoryDao().getMemoriesOfAssistant(MemoryRepository.profileScopeOf(dead)).map { it.content },
        )
        repo.setUserProfile(dead, "")
        assertNull("cleared, it is gone", repo.getUserProfile(dead))
    }

    /** A deletion resumed two hours later: the memories went first, the "About the user" row only then. */
    private suspend fun deleteAssistantProfileLater() {
        deleteAssistantWithMemories()
        db.openHelper.writableDatabase.execSQL(
            "UPDATE memory_trash SET deleted_at = deleted_at + ? WHERE assistant_id = ?",
            arrayOf<Any>(2L * 60 * 60 * 1000, MemoryRepository.profileScopeOf(dead)),
        )
    }

    @Test
    fun `memories whose profile row was wiped long after them still come back as listed`() = runBlocking {
        deleteAssistantProfileLater()

        assertEquals(2, repo.deletedAssistantPoolsInBin(setOf(live)).single().count)
        assertEquals(2, repo.restorePoolFromBin(dead, MemoryRepository.GLOBAL_MEMORY_ID, note = deletedAssistantNote("Lena")))
        assertEquals(2, repo.getMemoriesOfAssistant(MemoryRepository.GLOBAL_MEMORY_ID).size)
    }

    @Test
    fun `listed again, an assistant whose profile row went later gets both back`() = runBlocking {
        deleteAssistantProfileLater()

        assertEquals(2, repo.restorePoolFromBin(dead, dead, note = deletedAssistantNote(null)))
        assertEquals(2, repo.getMemoriesOfAssistant(dead).size)
        assertNotNull(repo.getUserProfile(dead))
    }

    @Test
    fun `only what went with the assistant comes back, never what he deleted himself`() = runBlocking {
        // His own decisions while the assistant lived: a delete, a merge, a settled conflict, and
        // an earlier "forget everything".
        repo.deleteMemory(repo.addMemory(dead, "User's old phone number ended in 42").id)
        val duplicate = repo.addMemory(dead, "User has a cat")
        val cat = repo.addMemory(dead, "User has a cat named Mochi")
        assertTrue(repo.mergeDuplicate(removeId = duplicate.id, keepId = cat.id, scopeId = dead))
        val bosch = repo.addMemory(dead, "User works at Bosch")
        val siemens = repo.addMemory(dead, "User works at Siemens")
        assertTrue(repo.resolveConflict(survivorId = siemens.id, sourceId = bosch.id, newContent = "User works at Siemens"))
        db.memoryDao().insertTrash(
            me.rerere.rikkahub.data.db.entity.MemoryTrashEntity(
                originalId = 9_999, assistantId = dead, content = "User lived in Ganja", tags = null, pinned = false,
                createdAt = 1L, sourceConversationId = null, entityIds = "",
                deletedAt = System.currentTimeMillis() - 2L * 60 * 60 * 1000, reason = "wiped",
            ),
        )
        // Then the assistant goes, with what it still held.
        repo.deleteMemoriesOfAssistant(dead)

        assertEquals(2, repo.deletedAssistantPoolsInBin(setOf(live)).single().count)
        assertEquals(2, repo.restorePoolFromBin(dead, MemoryRepository.GLOBAL_MEMORY_ID, note = deletedAssistantNote("Lena")))

        assertEquals(
            setOf("User has a cat named Mochi", "User works at Siemens"),
            repo.getMemoriesOfAssistant(MemoryRepository.GLOBAL_MEMORY_ID).map { it.content }.toSet(),
        )
        assertEquals(
            setOf("User's old phone number ended in 42", "User has a cat", "User works at Bosch", "User lived in Ganja"),
            repo.recentlyDeleted(dead).map { it.content }.toSet(),
        )
    }

    @Test
    fun `the shared pool and live assistants are never listed as deleted`() = runBlocking {
        repo.addMemory(MemoryRepository.GLOBAL_MEMORY_ID, "User likes green tea")
        repo.addMemory(live, "User plays chess")
        repo.deleteMemory(repo.getMemoriesOfAssistant(MemoryRepository.GLOBAL_MEMORY_ID).single().id)
        repo.deleteMemory(repo.getMemoriesOfAssistant(live).single().id)

        assertTrue(repo.deletedAssistantPoolsInBin(setOf(live)).isEmpty())
    }
}
