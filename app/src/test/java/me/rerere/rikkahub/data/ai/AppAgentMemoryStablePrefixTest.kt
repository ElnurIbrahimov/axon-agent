package me.rerere.rikkahub.data.ai

import android.app.Application
import androidx.room.Room
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.ai.memory.JournalStore
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.SelfModelEntity
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.repository.MemoryRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Memory plan 4.2 - [AppAgentMemory.stablePrefix] serves the scope's self-model only with the
 * self-model switch and the assistant's memory on, and keeps serving the same text while the
 * row's built time is unchanged.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AppAgentMemoryStablePrefixTest {

    private lateinit var db: AppDatabase
    private lateinit var repo: MemoryRepository
    private val shared = Assistant(enableMemory = true, useGlobalMemory = true)
    private val own = Assistant(enableMemory = true, useGlobalMemory = false)
    private val memoryOff = Assistant(enableMemory = false, useGlobalMemory = true)
    private val settings = MutableStateFlow(Settings(assistants = listOf(shared, own, memoryOff), memorySelfModel = true))
    private val global = MemoryRepository.GLOBAL_MEMORY_ID

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = MemoryRepository(db.memoryDao(), database = db)
    }

    @After
    fun tearDown() = db.close()

    private fun memory(wired: Boolean = true) = AppAgentMemory(
        repo,
        JournalStore(createTempDirectory().toFile()),
        beliefDao = if (wired) db.beliefDao() else null,
        settings = if (wired) settings else null,
    )

    private suspend fun built(scope: String, text: String, builtAt: Long) =
        db.beliefDao().upsertSelfModel(SelfModelEntity(scope = scope, text = text, inputsHash = "h$builtAt", builtAt = builtAt))

    @Test
    fun `serves the scope's self-model`() = runBlocking {
        built(global, "shared self-model", 1L)
        built(own.id.toString(), "own self-model", 1L)
        val memory = memory()

        assertEquals("shared self-model", memory.stablePrefix(shared.id.toString(), useGlobalMemory = true))
        assertEquals("own self-model", memory.stablePrefix(own.id.toString(), useGlobalMemory = false))
    }

    @Test
    fun `empty when the self-model switch is off`() = runBlocking {
        built(global, "shared self-model", 1L)
        settings.value = settings.value.copy(memorySelfModel = false)

        assertEquals("", memory().stablePrefix(shared.id.toString(), useGlobalMemory = true))
    }

    @Test
    fun `empty when the assistant's memory is off or the assistant is unknown`() = runBlocking {
        built(global, "shared self-model", 1L)
        val memory = memory()

        assertEquals("", memory.stablePrefix(memoryOff.id.toString(), useGlobalMemory = true))
        assertEquals("", memory.stablePrefix(Assistant().id.toString(), useGlobalMemory = true))
    }

    @Test
    fun `empty when nothing was built or nothing is wired`() = runBlocking {
        assertEquals("", memory().stablePrefix(shared.id.toString(), useGlobalMemory = true))
        built(global, "shared self-model", 1L)
        assertEquals("", memory(wired = false).stablePrefix(shared.id.toString(), useGlobalMemory = true))
    }

    @Test
    fun `the served text changes only with the built time`() = runBlocking {
        val memory = memory()
        built(global, "night one", 100L)
        assertEquals("night one", memory.stablePrefix(shared.id.toString(), useGlobalMemory = true))

        // The same built time: what was served stays, byte for byte.
        built(global, "night one, touched", 100L)
        assertEquals("night one", memory.stablePrefix(shared.id.toString(), useGlobalMemory = true))

        built(global, "night two", 200L)
        assertEquals("night two", memory.stablePrefix(shared.id.toString(), useGlobalMemory = true))

        db.beliefDao().deleteSelfModel(global)
        assertEquals("", memory.stablePrefix(shared.id.toString(), useGlobalMemory = true))
    }

    @Test
    fun `a switch turned back on serves the stored text again`() = runBlocking {
        val memory = memory()
        built(global, "night one", 100L)
        settings.value = settings.value.copy(memorySelfModel = false)
        assertEquals("", memory.stablePrefix(shared.id.toString(), useGlobalMemory = true))

        settings.value = settings.value.copy(memorySelfModel = true)
        assertEquals("night one", memory.stablePrefix(shared.id.toString(), useGlobalMemory = true))
    }
}
