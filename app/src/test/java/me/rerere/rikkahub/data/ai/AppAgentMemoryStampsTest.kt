package me.rerere.rikkahub.data.ai

import android.app.Application
import androidx.room.Room
import kotlin.io.path.createTempDirectory
import kotlin.uuid.Uuid
import kotlinx.coroutines.runBlocking
import me.rerere.ai.agent.ports.MemorySnapshot
import me.rerere.rikkahub.data.ai.memory.JournalStore
import me.rerere.rikkahub.data.ai.memory.STALE_TAG
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.data.repository.MemoryRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The stamps a chat on the phone checks its kept prompt by, through [AppAgentMemory] and a real
 * store: the memories as they were served, every pool the recall read, and a new stamp for a new
 * text or a new mark.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AppAgentMemoryStampsTest {

    private lateinit var db: AppDatabase
    private lateinit var repo: MemoryRepository
    private lateinit var memory: AppAgentMemory
    private val member = Uuid.random()

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = MemoryRepository(db.memoryDao(), database = db)
        memory = AppAgentMemory(repo, JournalStore(createTempDirectory().toFile()))
    }

    @After
    fun tearDown() = db.close()

    private fun AssistantMemory.snapshot() = MemorySnapshot(id = id, content = content, pinned = pinned, tags = tags)

    private suspend fun stampsNow(ids: List<Int>, sharedPool: Boolean = false) =
        memory.servedStamps(member, useGlobalMemory = false, ids = ids, sharedPool = sharedPool)

    @Test
    fun `a room member's stamps cover the shared pool its recall read`() = runBlocking {
        val own = repo.addMemory(member.toString(), "Mira keeps the budget sheet.")
        val shared = repo.addMemory(MemoryRepository.GLOBAL_MEMORY_ID, "The owner is vegetarian.")
        val ids = listOf(own.id, shared.id)

        val served = memory.sizedPrompt(member, useGlobalMemory = false, memories = listOf(own.snapshot(), shared.snapshot()), maxChars = 4_000)

        assertEquals(ids.toSet(), served.usedIds.toSet())
        assertNotNull(served.stamps[shared.id])
        assertEquals("as served, as now", served.stamps[shared.id], stampsNow(ids, sharedPool = true)[shared.id])
        assertEquals(served.stamps[own.id], stampsNow(ids, sharedPool = true)[own.id])
        assertNull("outside a room the shared pool is not this assistant's", stampsNow(ids)[shared.id])

        repo.updateContent(shared.id, "The owner is vegan.", MemoryRepository.GLOBAL_MEMORY_ID)

        assertNotEquals("an edit to a shared memory is seen", served.stamps[shared.id], stampsNow(ids, sharedPool = true)[shared.id])
    }

    @Test
    fun `the stamps are the memories as they were served, and a stale mark stamps anew`() = runBlocking {
        val row = repo.addMemory(member.toString(), "Arif's left knee hurts on long descents.")
        val recalled = row.snapshot()
        // Edited after the recall read it and before the prompt was built.
        repo.updateContent(row.id, "Arif's left knee is fine again.", member.toString())

        val stale = memory.sizedPrompt(member, useGlobalMemory = false, memories = listOf(recalled), maxChars = 4_000)

        assertEquals(listOf(row.id), stale.usedIds)
        assertNotEquals("the prompt carries the old text, and its stamp says so", stale.stamps[row.id], stampsNow(listOf(row.id))[row.id])

        val current = memory.sizedPrompt(
            member,
            useGlobalMemory = false,
            memories = repo.getByIds(listOf(row.id)).map { it.snapshot() },
            maxChars = 4_000,
        )
        assertEquals(current.stamps[row.id], stampsNow(listOf(row.id))[row.id])

        repo.setTags(row.id, listOf(STALE_TAG))

        assertNotEquals("a memory marked as maybe outdated reads differently", current.stamps[row.id], stampsNow(listOf(row.id))[row.id])
    }
}
