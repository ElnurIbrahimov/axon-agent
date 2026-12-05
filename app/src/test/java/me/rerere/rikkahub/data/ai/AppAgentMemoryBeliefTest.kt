package me.rerere.rikkahub.data.ai

import android.app.Application
import androidx.room.Room
import kotlin.io.path.createTempDirectory
import kotlin.uuid.Uuid
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.agent.ports.MemorySnapshot
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.memory.JournalStore
import me.rerere.rikkahub.data.ai.memory.belief.BeliefSource
import me.rerere.rikkahub.data.db.AppDatabase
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
 * Memory plan 1.7 end to end through [AppAgentMemory] and a real store: memory_tool records where a
 * row came from, the turn's memory section labels what is not a plain fact he said and leaves quiet
 * rows out, and memory_search hits carry the same label.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AppAgentMemoryBeliefTest {

    private lateinit var db: AppDatabase
    private lateinit var repo: MemoryRepository
    private lateinit var memory: AppAgentMemory
    private val assistant = Uuid.random()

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

    private fun tool(name: String) =
        memory.buildTools(Json, assistant, useGlobalMemory = false, conversationId = "c1").first { it.name == name }

    private suspend fun create(arguments: String): AssistantMemory {
        val text = (tool("memory_tool").execute(Json.parseToJsonElement(arguments)).first() as UIMessagePart.Text).text
        val id = Json.parseToJsonElement(text).jsonObject["id"]!!.jsonPrimitive.int
        return repo.getByIds(listOf(id)).single()
    }

    private fun AssistantMemory.snapshot() =
        MemorySnapshot(id = id, content = content, pinned = pinned, createdAt = createdAt, updatedAt = updatedAt, tags = tags)

    @Test
    fun `memory_tool create records where it came from`() = runBlocking {
        val said = create("""{"action":"create","content":"User's dentist appointment is on 15 December","source":"said","hedge":"maybe"}""")
        val saidView = repo.beliefs!!.view(said.id)!!
        assertEquals(BeliefSource.SAID, saidView.source)
        assertEquals("maybe", saidView.hedge)
        assertTrue("a hedge lowers the start (${saidView.conf0})", saidView.conf0 < 0.85)

        val guessed = create("""{"action":"create","content":"User seems to work late on Fridays"}""")
        val guessedView = repo.beliefs!!.view(guessed.id)!!
        assertEquals(BeliefSource.INFERRED, guessedView.source)
        assertEquals(0.50, guessedView.conf0, 1e-9)
    }

    @Test
    fun `the turn's section labels what is not plain and leaves quiet rows out`() = runBlocking {
        val plain = create("""{"action":"create","content":"User lives in Baku","source":"said"}""")
        val guessed = create("""{"action":"create","content":"User seems to work late on Fridays"}""")
        val hidden = create("""{"action":"create","content":"User's divorce was hard","source":"said"}""")
        repo.beliefs!!.setQuiet(hidden.id, true)

        val block = memory.prompt(
            assistant,
            useGlobalMemory = false,
            memories = listOf(plain, guessed, hidden).map { it.snapshot() },
            contextTokens = null,
        )

        assertFalse(block.text, block.text.contains("divorce"))
        assertFalse("a quiet row is not stamped as used", hidden.id in block.usedIds)
        assertTrue(block.text, block.text.contains("\"how\": \"inferred by Axon, unconfirmed\""))
        assertTrue(block.text, block.text.contains("\"confidence\": \"low\""))
        assertEquals("only the inferred row is labelled", 1, Regex("\"how\"").findAll(block.text).count())
        assertTrue(block.text.contains("User lives in Baku"))
    }

    @Test
    fun `memory_search says how an inferred hit is known`() = runBlocking {
        val guessed = create("""{"action":"create","content":"User seems to work late on Fridays"}""")
        val text = (tool("memory_search").execute(Json.parseToJsonElement("""{"query":"work late Fridays"}""")).first() as UIMessagePart.Text).text
        val hit = Json.parseToJsonElement(text).jsonArray.map { it.jsonObject }
            .first { it["id"]!!.jsonPrimitive.int == guessed.id }
        assertEquals("inferred by Axon, unconfirmed", hit["how"]!!.jsonPrimitive.content)
        assertEquals("unsure", hit["confidence"]!!.jsonPrimitive.content)
    }
}
