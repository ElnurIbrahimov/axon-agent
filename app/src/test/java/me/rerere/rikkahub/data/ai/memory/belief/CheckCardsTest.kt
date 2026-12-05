package me.rerere.rikkahub.data.ai.memory.belief

import android.app.Application
import androidx.room.Room
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.dao.BeliefDao
import me.rerere.rikkahub.data.db.entity.MemoryBeliefEntity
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
 * Memory plan Batch 2 - the Today "Check this" card: the oldest waiting question of a live memory
 * shows; "True" is his confirmation, "Not true" evidence against (and the belief opens to
 * rewriting), "Skip" nothing. Every answer takes the card away.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CheckCardsTest {

    private lateinit var db: AppDatabase
    private lateinit var dao: BeliefDao
    private lateinit var ledger: BeliefLedger
    private val now = 1_763_800_000_000L // 2025-11-22, UTC

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.beliefDao()
        ledger = BeliefLedger(dao) { now }
    }

    @After
    fun tearDown() = db.close()

    private suspend fun withCard(memoryId: Int, question: String, at: Long, quiet: Boolean = false) {
        val card = buildJsonObject {
            put("question", question)
            put("at", at)
        }
        dao.upsertBelief(
            MemoryBeliefEntity(
                memoryId = memoryId,
                sourceType = "said",
                conf0 = 0.7,
                confidence = 0.7,
                quiet = quiet,
                metaJson = BeliefMeta.with("""{"keep":"me"}""", BeliefMeta.CHECK_CARD, card),
                createdAt = 1L,
                updatedAt = 1L,
            ),
        )
    }

    @Test
    fun `the oldest waiting card of a live, unquiet memory shows`() = runBlocking {
        withCard(1, "Do you still work at Acme?", at = 300L)
        withCard(2, "Is Ilqar still your manager?", at = 100L)
        withCard(3, "Muted question", at = 50L, quiet = true)
        withCard(4, "About a deleted memory", at = 10L)

        val card = CheckCards.pending(dao) { id -> id != 4 }

        assertEquals(CheckCard(2, "Is Ilqar still your manager?", 100L), card)
        assertNull(CheckCards.pending(dao) { false })
    }

    @Test
    fun `True is his confirmation and the card goes away`() = runBlocking {
        withCard(1, "Do you still work at Acme?", at = 100L)
        val card = CheckCards.pending(dao) { true }!!

        CheckCards.answer(ledger, dao, card, OwnerAnswer.TRUE, now, ZoneOffset.UTC)

        val evidence = dao.evidenceFor(1)
        assertEquals(listOf(EvidenceChannel.OWNER to 1), evidence.map { it.channel to it.polarity })
        val row = dao.getBelief(1)!!
        assertTrue("confidence rose (${row.confidence})", row.confidence > 0.7)
        assertFalse(BeliefMeta.has(row.metaJson, BeliefMeta.CHECK_CARD))
        assertEquals("other meta stays", JsonPrimitive("me"), BeliefMeta.parse(row.metaJson)["keep"])
        assertEquals(now, row.askedAt)
        assertNull(CheckCards.pending(dao) { true })
    }

    @Test
    fun `Not true is evidence against and opens the belief to rewriting`() = runBlocking {
        withCard(1, "Do you still work at Acme?", at = 100L)

        CheckCards.answer(ledger, dao, CheckCards.pending(dao) { true }!!, OwnerAnswer.NOT_TRUE, now, ZoneOffset.UTC)

        val evidence = dao.evidenceFor(1).single()
        assertEquals(EvidenceChannel.CONTRADICTION, evidence.channel)
        assertEquals(-1, evidence.polarity)
        val row = dao.getBelief(1)!!
        assertTrue("confidence fell (${row.confidence})", row.confidence < 0.7)
        assertNotNull(row.labileUntil)
        assertTrue(row.labileUntil!! > now)
        assertFalse(BeliefMeta.has(row.metaJson, BeliefMeta.CHECK_CARD))
    }

    @Test
    fun `Skip records nothing but still takes the card away`() = runBlocking {
        withCard(1, "Do you still work at Acme?", at = 100L)

        CheckCards.answer(ledger, dao, CheckCards.pending(dao) { true }!!, OwnerAnswer.SKIP, now, ZoneOffset.UTC)

        assertTrue(dao.evidenceFor(1).isEmpty())
        assertEquals(0.7, dao.getBelief(1)!!.confidence, 1e-9)
        assertNull(CheckCards.pending(dao) { true })
    }

    @Test
    fun `a blank or unreadable card is no card`() {
        val base = MemoryBeliefEntity(memoryId = 1, sourceType = "said", conf0 = 0.7, confidence = 0.7, createdAt = 1L, updatedAt = 5L)
        assertNull(CheckCards.cardOf(base))
        assertNull(CheckCards.cardOf(base.copy(metaJson = """{"check_card":{"question":"  "}}""")))
        assertNull(CheckCards.cardOf(base.copy(metaJson = "check_card, not json")))
        assertEquals(CheckCard(1, "Still true?", 5L), CheckCards.cardOf(base.copy(metaJson = """{"check_card":{"question":"Still true?"}}""")))
    }
}
