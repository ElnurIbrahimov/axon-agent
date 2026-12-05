package me.rerere.rikkahub.data.ai.memory.belief

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.ai.memory.MemoryOp
import me.rerere.rikkahub.data.ai.memory.applyMemoryOps
import me.rerere.rikkahub.data.ai.memory.belief.BeliefGate.Writer
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.repository.MemoryRepository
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
 * Plan 1.6 - reconsolidation: who may rewrite a memory, and what a correction of a memory the
 * reply used while sure of it sets off (contradiction evidence, probes a day and a week later).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ReconsolidationGateTest {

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

    private fun view(labileUntil: Long?, confidence: Double = 0.85) = BeliefView(
        memoryId = 1,
        source = BeliefSource.SAID,
        hedge = null,
        conf0 = 0.85,
        confidence = confidence,
        support = 0,
        against = 0,
        lastTestedAt = null,
        nextTestAt = null,
        labileUntil = labileUntil,
        hyperStage = 0,
        quiet = false,
        backfilled = false,
    )

    @Test
    fun `who may rewrite`() {
        val now = 1_000_000L
        val calm = view(labileUntil = null)
        val labile = view(labileUntil = now + 1)
        assertTrue(BeliefGate.mayRewrite(Writer.OWNER, calm, anchorsPreserved = false, nowMs = now))
        assertTrue(BeliefGate.mayRewrite(Writer.OWNER, null, anchorsPreserved = false, nowMs = now))
        assertTrue(BeliefGate.mayRewrite(Writer.EXTRACTION_CONFLICT, calm, anchorsPreserved = false, nowMs = now))
        assertTrue(BeliefGate.mayRewrite(Writer.EXTRACTION_UPDATE, calm, anchorsPreserved = true, nowMs = now))
        assertFalse(BeliefGate.mayRewrite(Writer.EXTRACTION_UPDATE, calm, anchorsPreserved = false, nowMs = now))
        assertFalse(BeliefGate.mayRewrite(Writer.EXTRACTION_UPDATE, null, anchorsPreserved = false, nowMs = now))
        assertTrue(BeliefGate.mayRewrite(Writer.EXTRACTION_UPDATE, labile, anchorsPreserved = false, nowMs = now))
        assertFalse(BeliefGate.mayRewrite(Writer.EXTRACTION_UPDATE, view(labileUntil = now - 1), anchorsPreserved = false, nowMs = now))
        for (writer in listOf(Writer.NIGHTLY, Writer.INFERRED)) {
            assertFalse("$writer may only add evidence", BeliefGate.mayRewrite(writer, labile, anchorsPreserved = true, nowMs = now))
        }
    }

    @Test
    fun `an update keeps its anchors only when every date, number and name survives`() {
        assertFalse(Reconsolidation.anchorsPreserved("User's gym class is at 7 on Mondays", "User goes to a gym class"))
        assertTrue(Reconsolidation.anchorsPreserved("User likes Vim", "User likes Vim and uses it every day"))
    }

    @Test
    fun `only a conflict on a recalled row he was sure of starts hypercorrection`() {
        assertTrue(Reconsolidation.startsHypercorrection(Writer.EXTRACTION_CONFLICT, recalled = true, before = view(null, 0.85)))
        assertFalse(Reconsolidation.startsHypercorrection(Writer.EXTRACTION_CONFLICT, recalled = false, before = view(null, 0.85)))
        assertFalse(Reconsolidation.startsHypercorrection(Writer.EXTRACTION_CONFLICT, recalled = true, before = view(null, 0.60)))
        assertFalse(Reconsolidation.startsHypercorrection(Writer.EXTRACTION_UPDATE, recalled = true, before = view(null, 0.95)))
    }

    @Test
    fun `a held-back update keeps the text and notes the contradiction`() = runBlocking {
        val id = repo.addMemory(scope, "User's gym class is at 7 on Mondays").id
        val rewritten = reconsolidateUpdate(
            repo = repo,
            op = MemoryOp.Update(id, "User goes to a gym class"),
            memoryAssistantId = scope,
            sourceConversationId = "c1",
            provenance = Provenance(BeliefSource.SAID, conversationId = "c1"),
            recalledIds = emptySet(),
            ownerMessage = null,
        )
        assertFalse(rewritten)
        assertEquals("User's gym class is at 7 on Mondays", repo.getByIds(listOf(id)).single().content)
        val note = db.beliefDao().evidenceFor(id).single { it.channel == EvidenceChannel.CONTRADICTION }
        assertEquals(-1, note.polarity)
        assertEquals(EvidenceKeys.contradiction("c1"), note.independenceKey)
        assertTrue(note.note.orEmpty().contains("User goes to a gym class"))
    }

    @Test
    fun `a labile row takes the update even when it drops an anchor`() = runBlocking {
        val id = repo.addMemory(scope, "User's gym class is at 7 on Mondays").id
        repo.beliefs!!.markLabile(id, System.currentTimeMillis() + 60_000)
        val rewritten = reconsolidateUpdate(
            repo, MemoryOp.Update(id, "User goes to a gym class"), scope, "c1",
            Provenance(BeliefSource.SAID, conversationId = "c1"), emptySet(), null,
        )
        assertTrue(rewritten)
        assertEquals("User goes to a gym class", repo.getByIds(listOf(id)).single().content)
    }

    @Test
    fun `a conflict on a recalled confident row schedules probes a day and a week later`() = runBlocking {
        val id = repo.addMemory(scope, "User lives in Baku").id
        val ledger = repo.beliefs!!
        ledger.recordNew(id, Provenance(BeliefSource.SAID))
        assertTrue(ledger.view(id)!!.confidence >= Reconsolidation.HYPER_MIN_CONFIDENCE)

        val before = System.currentTimeMillis()
        val applied = applyMemoryOps(
            ops = listOf(MemoryOp.Update(id, "User lives in Berlin", reason = "conflict")),
            offeredIds = setOf(id),
            memoryAssistantId = scope,
            sourceConversationId = "c1",
            repo = repo,
            journal = null,
            provenanceBase = Provenance(BeliefSource.SAID, conversationId = "c1"),
            recalledIds = setOf(id),
            ownerMessage = "No, I live in Berlin now",
        )
        val after = System.currentTimeMillis()

        assertEquals(listOf(id), applied.updated)
        assertEquals("User lives in Berlin", repo.getByIds(listOf(id)).single().content)
        val belief = db.beliefDao().getBelief(id)!!
        assertEquals(1, belief.hyperStage)
        assertTrue(belief.hyperDueAt!! in (before + DAY_MS)..(after + DAY_MS))
        // The probe looks for the wrong text in the revision the update wrote, cued by his words.
        val revision = repo.revisionsFor(id).single { it.id == belief.hyperRevisionId }
        assertEquals("User lives in Baku", revision.content)
        assertEquals("No, I live in Berlin now", BeliefLedger.hyperCueOf(belief.metaJson))
        // The old text is kept as a neutral note; the corrected text is his own words, so the
        // belief re-anchors at said-confidence instead of starting "unsure".
        val note = db.beliefDao().evidenceFor(id).single { it.channel == EvidenceChannel.CONTRADICTION }
        assertEquals(0, note.polarity)
        assertEquals(0.0, note.weight, 0.0)
        assertTrue(belief.confidence >= 0.80)

        // Passing the first probe sets the second about a week after the correction.
        ledger.advanceHypercorrection(id, true, belief.hyperDueAt!!)
        val second = db.beliefDao().getBelief(id)!!.hyperDueAt!!
        assertTrue(second in (before + 7 * DAY_MS)..(after + 8 * DAY_MS))
    }

    @Test
    fun `a conflict on a row the reply did not use, or one Axon was unsure of, starts nothing`() = runBlocking {
        val unused = repo.addMemory(scope, "User lives in Baku").id
        repo.beliefs!!.recordNew(unused, Provenance(BeliefSource.SAID))
        val unsure = repo.addMemory(scope, "User works at Siemens").id
        val now = System.currentTimeMillis()
        db.beliefDao().upsertBelief(
            me.rerere.rikkahub.data.db.entity.MemoryBeliefEntity(
                memoryId = unsure, sourceType = "inferred", conf0 = 0.5, confidence = 0.5, createdAt = now, updatedAt = now,
            ),
        )

        applyMemoryOps(
            ops = listOf(
                MemoryOp.Update(unused, "User lives in Berlin", reason = "conflict"),
                MemoryOp.Update(unsure, "User works at Bosch", reason = "conflict"),
            ),
            offeredIds = setOf(unused, unsure),
            memoryAssistantId = scope,
            sourceConversationId = "c1",
            repo = repo,
            journal = null,
            recalledIds = setOf(unsure),
            ownerMessage = "I moved to Berlin and work at Bosch now",
        )
        for (id in listOf(unused, unsure)) {
            val belief = db.beliefDao().getBelief(id)!!
            assertEquals(0, belief.hyperStage)
            assertNull(belief.hyperDueAt)
            assertTrue(db.beliefDao().evidenceFor(id).none { it.channel == EvidenceChannel.CONTRADICTION })
        }
        // The conflicts themselves still apply.
        assertEquals("User lives in Berlin", repo.getByIds(listOf(unused)).single().content)
        assertEquals("User works at Bosch", repo.getByIds(listOf(unsure)).single().content)
    }

    private companion object {
        const val DAY_MS = 24L * 60 * 60 * 1000
    }
}
