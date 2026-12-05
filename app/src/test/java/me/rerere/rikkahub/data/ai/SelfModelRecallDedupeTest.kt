package me.rerere.rikkahub.data.ai

import android.app.Application
import androidx.room.Room
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import me.rerere.ai.agent.ports.MemorySnapshot
import me.rerere.rikkahub.data.ai.memory.BEHAVIOR_KIND
import me.rerere.rikkahub.data.ai.memory.JournalStore
import me.rerere.rikkahub.data.ai.memory.belief.BeliefSource
import me.rerere.rikkahub.data.ai.memory.belief.Provenance
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.SelfModelEntity
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.data.repository.MemoryRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Memory plan 4.2 - while a self-model is served, his habits (kind:behavior) ride the stable
 * prefix, so the turn's recall leaves them out (and does not stamp them as used); with the switch
 * off, or before the first night builds one, they are recalled as before.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SelfModelRecallDedupeTest {

    private lateinit var db: AppDatabase
    private lateinit var repo: MemoryRepository
    private val assistant = Assistant(enableMemory = true, useGlobalMemory = true)
    private val settings = MutableStateFlow(Settings(assistants = listOf(assistant), memorySelfModel = true))

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = MemoryRepository(db.memoryDao(), database = db)
    }

    @After
    fun tearDown() = db.close()

    private fun memory() = AppAgentMemory(
        repo,
        JournalStore(createTempDirectory().toFile()),
        beliefDao = db.beliefDao(),
        settings = settings,
    )

    private fun AssistantMemory.snapshot() =
        MemorySnapshot(id = id, content = content, pinned = pinned, createdAt = createdAt, updatedAt = updatedAt, tags = tags)

    private suspend fun rows(): Pair<AssistantMemory, AssistantMemory> {
        val global = MemoryRepository.GLOBAL_MEMORY_ID
        val habit = repo.addMemory(global, "In research chats the user keeps the shorter reply (8 of 10, Sep–Nov).", provenance = Provenance(BeliefSource.DID))
        repo.setKind(habit.id, BEHAVIOR_KIND)
        val fact = repo.addMemory(global, "User lives in Baku")
        return repo.getByIds(listOf(habit.id)).single() to repo.getByIds(listOf(fact.id)).single()
    }

    private suspend fun selfModelBuilt() = db.beliefDao().upsertSelfModel(
        SelfModelEntity(
            scope = MemoryRepository.GLOBAL_MEMORY_ID,
            text = "## Working with the owner\nHabits (evidence counts):\n- In research chats the user keeps the shorter reply (8 of 10, Sep–Nov).",
            inputsHash = "h",
            builtAt = 1L,
        ),
    )

    @Test
    fun `habits leave the turn's recall when the self-model is on`() = runBlocking {
        val (habit, fact) = rows()
        selfModelBuilt()

        val block = memory().prompt(assistant.id, useGlobalMemory = true, memories = listOf(habit, fact).map { it.snapshot() })

        assertFalse(block.text, block.text.contains("keeps the shorter reply"))
        assertFalse("a habit left out is not stamped as used", habit.id in block.usedIds)
        assertTrue(block.text, block.text.contains("User lives in Baku"))
        assertEquals(listOf(fact.id), block.usedIds)
    }

    @Test
    fun `a habit the self-model leaves out stays in recall`() = runBlocking {
        val (habit, fact) = rows()
        val global = MemoryRepository.GLOBAL_MEMORY_ID
        val unsure = repo.addMemory(global, "In everyday chats the user keeps the reply with links (5 of 7, Nov).", provenance = Provenance(BeliefSource.DID))
        repo.setKind(unsure.id, BEHAVIOR_KIND)
        selfModelBuilt()

        val memories = listOf(habit, fact) + repo.getByIds(listOf(unsure.id))
        val block = memory().prompt(assistant.id, useGlobalMemory = true, memories = memories.map { it.snapshot() })

        assertFalse(block.text, block.text.contains("keeps the shorter reply"))
        assertTrue(block.text, block.text.contains("keeps the reply with links"))
        assertTrue(unsure.id in block.usedIds)
    }

    @Test
    fun `habits stay in recall until the first self-model is built`() = runBlocking {
        val (habit, fact) = rows()

        val block = memory().prompt(assistant.id, useGlobalMemory = true, memories = listOf(habit, fact).map { it.snapshot() })

        assertTrue(block.text, block.text.contains("keeps the shorter reply"))
        assertTrue(habit.id in block.usedIds)
    }

    @Test
    fun `habits are recalled as before when the self-model is off`() = runBlocking {
        val (habit, fact) = rows()
        selfModelBuilt()
        settings.value = settings.value.copy(memorySelfModel = false)

        val block = memory().prompt(assistant.id, useGlobalMemory = true, memories = listOf(habit, fact).map { it.snapshot() })

        assertTrue(block.text, block.text.contains("keeps the shorter reply"))
        assertTrue(habit.id in block.usedIds)
        assertTrue(fact.id in block.usedIds)
    }
}
