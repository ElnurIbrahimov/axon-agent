package me.rerere.rikkahub.data.repository

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.ai.memory.belief.BeliefSource
import me.rerere.rikkahub.data.ai.memory.belief.EvidenceChannel
import me.rerere.rikkahub.data.ai.memory.belief.EvidenceInput
import me.rerere.rikkahub.data.ai.memory.belief.EvidenceKeys
import me.rerere.rikkahub.data.ai.memory.belief.EvidenceWeights
import me.rerere.rikkahub.data.ai.memory.belief.Provenance
import me.rerere.rikkahub.data.db.AppDatabase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Plan 1.4 - the repository writes a memory's belief and moves it with the memory. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MemoryBeliefHooksTest {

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

    private val ledger get() = repo.beliefs!!

    private fun said(conversationId: String) = EvidenceInput(
        polarity = 1,
        channel = EvidenceChannel.SAID,
        independenceKey = EvidenceKeys.said(conversationId),
        weight = EvidenceWeights.SAID_AGAIN,
        conversationId = conversationId,
    )

    @Test
    fun `addMemory records where the memory came from`() = runBlocking {
        val hedged = repo.addMemory(
            scope,
            "User might move to Berlin",
            sourceConversationId = "c1",
            provenance = Provenance(BeliefSource.SAID, hedge = "might"),
        )
        val view = ledger.view(hedged.id)!!
        assertEquals(BeliefSource.SAID, view.source)
        assertEquals(0.40, view.conf0, EPS)
        assertEquals("might", view.hedge)
        // The chat it came from is noted (neutral), so saying it there again adds nothing.
        assertEquals(listOf(EvidenceKeys.said("c1")), ledger.evidence(hedged.id).map { it.independenceKey })
        assertEquals(0, view.support)

        val plain = repo.addMemory(scope, "User lives in Baku", sourceConversationId = "c1")
        assertEquals(BeliefSource.SAID to 0.85, ledger.view(plain.id)!!.let { it.source to it.conf0 })

        val typed = repo.addMemory(scope, "User's blood type is A+", provenance = Provenance(BeliefSource.OWNER))
        assertEquals(BeliefSource.OWNER to 0.95, ledger.view(typed.id)!!.let { it.source to it.conf0 })
    }

    @Test
    fun `the profile row and summaries get no said belief`() = runBlocking {
        val profile = repo.setUserProfile(scope, "Sam lives in Lisbon and builds Axon")!!
        assertNull(ledger.view(profile.id))

        val insight = repo.saveInsight(scope, "Kamran", insightId = null, content = "About Kamran, overall: a careful engineer")
        assertEquals(BeliefSource.INFERRED to 0.50, ledger.view(insight.id)!!.let { it.source to it.conf0 })
    }

    @Test
    fun `a paraphrase merge counts as said again, once per chat`() = runBlocking {
        val text = "User's sister Nigar lives in Ganja"
        val first = repo.reconcileExtracted(scope, text, sourceConversationId = "c1")

        val sameChat = repo.reconcileExtracted(scope, text, sourceConversationId = "c1")
        assertEquals(first.id, sameChat.id)
        assertEquals(0, ledger.view(first.id)!!.support)

        val otherChat = repo.reconcileExtracted(scope, text, sourceConversationId = "c2")
        assertEquals(first.id, otherChat.id)
        val view = ledger.view(first.id)!!
        assertEquals(1, view.support)
        assertTrue(view.confidence > 0.85)

        // An inferred writer (the journal) never confirms a belief, and neither does a hedged repeat.
        repo.reconcileExtracted(scope, text, provenance = Provenance(BeliefSource.INFERRED, conversationId = "c3"))
        repo.reconcileExtracted(scope, text, provenance = Provenance(BeliefSource.SAID, hedge = "maybe", conversationId = "c4"))
        assertEquals(1, ledger.view(first.id)!!.support)
    }

    @Test
    fun `his own edit re-anchors the belief`() = runBlocking {
        val row = repo.addMemory(scope, "User maybe likes jazz", sourceConversationId = "c1")
        assertEquals(0.85, ledger.view(row.id)!!.conf0, EPS)

        repo.updateContent(row.id, "User likes jazz", scopeId = scope)
        assertEquals("an edit without provenance changes nothing", BeliefSource.SAID, ledger.view(row.id)!!.source)

        repo.updateContent(row.id, "User loves jazz", scopeId = scope, provenance = Provenance(BeliefSource.OWNER))
        val view = ledger.view(row.id)!!
        assertEquals(BeliefSource.OWNER, view.source)
        assertEquals(0.95, view.conf0, EPS)
    }

    @Test
    fun `a deleted memory keeps its belief and a restore moves it to the new id`() = runBlocking {
        val row = repo.reconcileExtracted(scope, "User drinks coffee every morning", sourceConversationId = "c1")
        repo.reconcileExtracted(scope, "User drinks coffee every morning", sourceConversationId = "c2")

        assertTrue(repo.deleteMemory(row.id))
        assertNotNull("deleting keeps the belief, like the revisions", db.beliefDao().getBelief(row.id))

        val restored = repo.restoreFromTrash(repo.recentlyDeleted(scope).single().id)!!
        assertNotEquals(row.id, restored.id)
        assertNull(db.beliefDao().getBelief(row.id))
        assertEquals(1, ledger.view(restored.id)!!.support)
        assertEquals(2, ledger.evidence(restored.id).size)
    }

    @Test
    fun `merging duplicates moves the evidence to the kept row`() = runBlocking {
        val removed = repo.addMemory(scope, "User drinks coffee daily", sourceConversationId = "c1")
        val kept = repo.addMemory(scope, "User drinks coffee every day", sourceConversationId = "c5")
        ledger.addEvidence(removed.id, said("c2"))

        assertTrue(repo.mergeDuplicate(removeId = removed.id, keepId = kept.id, scopeId = scope))

        assertNull(ledger.view(removed.id))
        assertEquals(1, ledger.view(kept.id)!!.support)
        assertTrue(EvidenceKeys.said("c2") in ledger.evidence(kept.id).map { it.independenceKey })
    }

    @Test
    fun `resolving a conflict moves the loser's evidence to the survivor`() = runBlocking {
        val survivor = repo.addMemory(scope, "User lives in Baku", sourceConversationId = "c1")
        val loser = repo.addMemory(scope, "User lives in Ganja", sourceConversationId = "c2")
        ledger.addEvidence(loser.id, said("c3"))

        assertTrue(repo.resolveConflict(survivor.id, loser.id, "User moved from Ganja to Baku"))

        assertNull(ledger.view(loser.id))
        assertEquals(1, ledger.view(survivor.id)!!.support)
    }

    @Test
    fun `the nightly prune drops beliefs of memories gone for good only`() = runBlocking {
        val gone = repo.addMemory(scope, "User once had a red bike", sourceConversationId = "c1")
        val live = repo.addMemory(scope, "User lives in Baku", sourceConversationId = "c1")
        val binned = repo.addMemory(scope, "User likes green tea", sourceConversationId = "c1")
        repo.deleteMemory(gone.id)
        repo.deleteMemory(binned.id)
        val goneTrash = repo.recentlyDeleted(scope).single { it.originalId == gone.id }
        db.memoryDao().deleteTrash(goneTrash.id)

        assertEquals(1, repo.pruneBeliefOrphans())

        assertNull(db.beliefDao().getBelief(gone.id))
        assertTrue(db.beliefDao().evidenceFor(gone.id).isEmpty())
        assertNotNull(db.beliefDao().getBelief(live.id))
        assertNotNull("still restorable from the bin", db.beliefDao().getBelief(binned.id))
    }

    private companion object {
        const val EPS = 1e-9
    }
}
