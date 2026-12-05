package me.rerere.rikkahub.data.ai.memory

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.ai.buildCombinedExtractionPrompt
import me.rerere.rikkahub.data.ai.memory.belief.BeliefSource
import me.rerere.rikkahub.data.ai.memory.belief.Provenance
import me.rerere.rikkahub.data.ai.memory.belief.extractionProvenance
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.repository.MemoryRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Plan 1.5 - where an extracted fact came from sets how sure Axon starts out: his hedge, copied
 * verbatim, and whether it came from a tool result or accepted advice. The extractor's own
 * confidence is never used.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ExtractionProvenanceTest {

    private lateinit var db: AppDatabase
    private lateinit var repo: MemoryRepository
    private val scope = "a1"

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = MemoryRepository(db.memoryDao(), database = db)
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun `hedge and source tool are parsed from both op kinds`() {
        val ops = parseExtractionOps(
            """{"ops":[
                {"op":"add","content":"User thinks he may move to Berlin next year","hedge":"bəlkə"},
                {"op":"add","content":"User's dentist appointment is on 2026-12-03","source":"tool"},
                {"op":"update","id":4,"content":"User maybe prefers tea over coffee now","hedge":"maybe","source":"assistant"}
            ]}""",
        )
        val said = ops[0] as MemoryOp.Add
        assertEquals("bəlkə", said.hedge)
        assertFalse(said.fromTool)
        val seen = ops[1] as MemoryOp.Add
        assertTrue(seen.fromTool)
        assertFalse(seen.fromAssistant)
        assertNull(seen.hedge)
        val advice = ops[2] as MemoryOp.Update
        assertEquals("maybe", advice.hedge)
        assertTrue(advice.fromAssistant)
        assertFalse(advice.fromTool)
    }

    @Test
    fun `a hedge longer than a short phrase is dropped`() {
        val op = parseExtractionOps(
            """{"ops":[{"op":"add","content":"User may move to Berlin next year","hedge":"${"x".repeat(HEDGE_MAX_CHARS + 1)}"}]}""",
        ).single() as MemoryOp.Add
        assertNull(op.hedge)
    }

    @Test
    fun `both extraction prompts ask for his hedge verbatim and for tool sources`() {
        for (prompt in listOf(buildMemoryExtractionPrompt("User: hi"), buildCombinedExtractionPrompt("User: hi"))) {
            assertTrue(prompt.contains("copy his hedge words verbatim"))
            assertTrue(prompt.contains("keep the hedge in content"))
            assertTrue(prompt.contains("\"source\":\"tool\" when the fact comes only from a tool result"))
            // Accepted advice keeps its own marker.
            assertTrue(prompt.contains("\"source\":\"assistant\""))
        }
    }

    @Test
    fun `provenance follows the op`() {
        val base = Provenance(BeliefSource.SAID, conversationId = "c1")
        val plain = extractionProvenance(MemoryOp.Add("User uses Vim every day"), null, "c9")!!
        assertEquals(BeliefSource.SAID, plain.source)
        assertEquals("c9", plain.conversationId)
        assertFalse(plain.viaCompaction)

        assertEquals(BeliefSource.ADVICE, extractionProvenance(MemoryOp.Add("User decided to stretch daily", fromAssistant = true), base, "c1")!!.source)
        // A tool result is what Axon saw, whatever else the op says.
        assertEquals(
            BeliefSource.SEEN,
            extractionProvenance(MemoryOp.Update(3, "User's flight leaves on 2026-12-03", fromTool = true, fromAssistant = true), base, "c1")!!.source,
        )

        val distilled = extractionProvenance(MemoryOp.Add("User may move to Berlin", hedge = "may"), base.copy(viaCompaction = true), "c1")!!
        assertEquals("may", distilled.hedge)
        assertTrue(distilled.viaCompaction)
        assertEquals("c1", distilled.conversationId)

        assertNull(extractionProvenance(MemoryOp.Journal(type = "decision", content = "Will switch banks"), base, "c1"))
    }

    @Test
    fun `the hedge lexicon fills in when the extractor copied none`() {
        val provenance = extractionProvenance(MemoryOp.Add("User thinks maybe he will move to Berlin"), null, "c1")!!
        assertNotNull(provenance.hedge)
    }

    @Test
    fun `the store receives the provenance of each op`() = runBlocking {
        val applied = applyMemoryOps(
            ops = listOf(
                MemoryOp.Add("User's flight to Baku leaves on 2026-12-03", fromTool = true),
                MemoryOp.Add("User decided to stretch every morning, as the assistant suggested", fromAssistant = true),
                MemoryOp.Add("User may move to Berlin next year", hedge = "bəlkə"),
            ),
            offeredIds = emptySet(),
            memoryAssistantId = scope,
            sourceConversationId = "c1",
            repo = repo,
            journal = null,
            provenanceBase = Provenance(BeliefSource.SAID, conversationId = "c1"),
        )
        assertEquals(3, applied.added.size)
        val beliefs = applied.added.map { db.beliefDao().getBelief(it) }
        assertEquals(listOf("seen", "advice", "said"), beliefs.map { it?.sourceType })
        assertEquals("bəlkə", beliefs[2]?.hedge)
    }
}
