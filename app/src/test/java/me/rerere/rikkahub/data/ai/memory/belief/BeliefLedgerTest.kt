package me.rerere.rikkahub.data.ai.memory.belief

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.dao.BeliefDao
import me.rerere.rikkahub.data.db.entity.MemoryIdeaEntity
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

/** Plan 1.4 - the belief ledger over real Room: evidence counts once per source and follows the memory. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BeliefLedgerTest {

    private lateinit var db: AppDatabase
    private lateinit var dao: BeliefDao
    private lateinit var ledger: BeliefLedger
    private var now = T0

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

    private fun said(conversationId: String) = EvidenceInput(
        polarity = 1,
        channel = EvidenceChannel.SAID,
        independenceKey = EvidenceKeys.said(conversationId),
        weight = EvidenceWeights.SAID_AGAIN,
        conversationId = conversationId,
    )

    private fun ownerConfirm(day: String) = EvidenceInput(
        polarity = 1,
        channel = EvidenceChannel.OWNER,
        independenceKey = EvidenceKeys.owner(day),
        weight = EvidenceWeights.OWNER_CONFIRM,
    )

    @Test
    fun `a restatement in the same chat adds nothing and another chat adds one support`() = runBlocking {
        ledger.recordNew(1, Provenance(BeliefSource.SAID, conversationId = "c1"))
        assertEquals(0.85, ledger.view(1)!!.confidence, EPS)

        assertFalse("the chat it was first said in already counted", ledger.addEvidence(1, said("c1")))
        assertEquals(0, ledger.view(1)!!.support)
        assertEquals(0.85, ledger.view(1)!!.confidence, EPS)

        assertTrue(ledger.addEvidence(1, said("c2")))
        val view = ledger.view(1)!!
        assertEquals(1, view.support)
        assertEquals(0.919, view.confidence, 0.001)
    }

    @Test
    fun `the same independence key counts once`() = runBlocking {
        assertTrue(ledger.addEvidence(2, ownerConfirm("2026-11-22")))
        assertFalse(ledger.addEvidence(2, ownerConfirm("2026-11-22")))
        assertEquals(1, ledger.evidence(2).size)
        // No belief existed: a default one was made (said, 0.70) and the confirmation counted on top.
        val view = ledger.view(2)!!
        assertEquals(BeliefSource.SAID, view.source)
        assertEquals(0.70, view.conf0, EPS)
        assertEquals(0.913, view.confidence, 0.001)
    }

    @Test
    fun `recordNew leaves a belief alone unless he edits it himself`() = runBlocking {
        ledger.recordNew(3, Provenance(BeliefSource.SAID, hedge = "maybe"))
        assertEquals(0.40, ledger.view(3)!!.conf0, EPS)
        assertEquals("maybe", ledger.view(3)!!.hedge)

        ledger.recordNew(3, Provenance(BeliefSource.SAID))
        assertEquals(0.40, ledger.view(3)!!.conf0, EPS)

        ledger.recordNew(3, Provenance(BeliefSource.OWNER))
        val view = ledger.view(3)!!
        assertEquals(BeliefSource.OWNER, view.source)
        assertEquals(0.95, view.conf0, EPS)
        assertEquals(0.95, view.confidence, EPS)
        assertNull(view.hedge)
    }

    @Test
    fun `reassign moves belief and evidence to the restored id`() = runBlocking {
        ledger.recordNew(4, Provenance(BeliefSource.SAID, conversationId = "c1"))
        ledger.addEvidence(4, said("c2"))

        ledger.reassign(4, 40)

        assertNull(ledger.view(4))
        assertTrue(ledger.evidence(4).isEmpty())
        assertEquals(1, ledger.view(40)!!.support)
        assertEquals(2, ledger.evidence(40).size)
    }

    @Test
    fun `moveEvidence carries support to the kept row and drops the merged row's belief`() = runBlocking {
        ledger.recordNew(5, Provenance(BeliefSource.SAID, conversationId = "c1"))
        ledger.recordNew(6, Provenance(BeliefSource.SAID, conversationId = "c9"))
        ledger.addEvidence(5, said("c2"))

        ledger.moveEvidence(5, 6)

        assertNull(ledger.view(5))
        assertEquals(1, ledger.view(6)!!.support)
        assertEquals(setOf("said:c1", "said:c2", "said:c9"), ledger.evidence(6).map { it.independenceKey }.toSet())
    }

    @Test
    fun `pruneOrphans drops rows of memories gone for good and keeps live, binned and newer ones`() = runBlocking {
        listOf(1, 2, 3, 9).forEach { ledger.recordNew(it, Provenance(BeliefSource.SAID, conversationId = "c$it")) }
        ledger.addEvidence(3, said("c30"))
        dao.upsertIdea(MemoryIdeaEntity(memoryId = 3, status = "active", originType = "chat", createdAt = now, updatedAt = now))

        // 9 is above every id the caller knew about: written after its read, so it stays.
        val pruned = ledger.pruneOrphans(liveIds = setOf(1, 5), trashOriginalIds = setOf(2))

        assertEquals(1, pruned)
        assertNull(ledger.view(3))
        assertTrue(ledger.evidence(3).isEmpty())
        assertNull(dao.getIdea(3))
        assertNotNull(ledger.view(1))
        assertNotNull(ledger.view(2))
        assertNotNull(ledger.view(9))
    }

    @Test
    fun `a passed re-test doubles the interval, up to a year`() = runBlocking {
        ledger.scheduleTest(7, "{\"probe\":\"chat_topic\"}", nextAtMs = now, intervalDays = 7.0)
        ledger.recordTestResult(7, passed = true, nowMs = now)

        val row = dao.getBelief(7)!!
        assertEquals(14.0, row.testIntervalDays!!, EPS)
        assertEquals(1, row.testPasses)
        assertEquals(now, row.lastTestedAt)
        assertEquals(now + 14 * DAY_MS, row.nextTestAt)
        assertEquals("{\"probe\":\"chat_topic\"}", row.testJson)
        val retest = ledger.evidence(7).single { it.channel == EvidenceChannel.RETEST }
        assertEquals(1, retest.polarity)
        assertEquals(EvidenceWeights.RETEST_PASS, retest.weight, EPS)

        ledger.scheduleTest(7, row.testJson, nextAtMs = now, intervalDays = 300.0)
        ledger.recordTestResult(7, passed = true, nowMs = now + 3 * DAY_MS)
        assertEquals(365.0, dao.getBelief(7)!!.testIntervalDays!!, EPS)
        assertEquals(2, dao.getBelief(7)!!.testPasses)
    }

    @Test
    fun `a failed re-test resets to three days`() = runBlocking {
        ledger.recordNew(8, Provenance(BeliefSource.SAID))
        ledger.scheduleTest(8, "{}", nextAtMs = now, intervalDays = 28.0)
        ledger.recordTestResult(8, passed = false, nowMs = now)

        val row = dao.getBelief(8)!!
        assertEquals(3.0, row.testIntervalDays!!, EPS)
        assertEquals(1, row.testFails)
        assertEquals(now + 3 * DAY_MS, row.nextTestAt)
        val view = ledger.view(8)!!
        assertEquals(1, view.against)
        // 0.85 with one failed re-test (-1.2).
        assertEquals(0.631, view.confidence, 0.001)
    }

    @Test
    fun `a failed re-test does not make the row labile`() = runBlocking {
        ledger.recordNew(8, Provenance(BeliefSource.SAID))
        ledger.scheduleTest(8, "{}", nextAtMs = now, intervalDays = 28.0)
        ledger.recordTestResult(8, passed = false, nowMs = now)

        // A missed re-test is not his contradiction: the extractor is not told to rewrite it.
        assertNull(dao.getBelief(8)!!.labileUntil)
        assertFalse(ledger.view(8)!!.isLabile(now + HOUR_MS))

        // A row he did contradict stays open for its own window, no longer and no shorter.
        ledger.markLabile(9, now + 10 * HOUR_MS)
        ledger.scheduleTest(9, "{}", nextAtMs = now, intervalDays = 28.0)
        ledger.recordTestResult(9, passed = false, nowMs = now)
        assertEquals(now + 10 * HOUR_MS, dao.getBelief(9)!!.labileUntil)
    }

    @Test
    fun `dueTests returns only beliefs whose test is due`() = runBlocking {
        ledger.scheduleTest(10, "{}", nextAtMs = now - 1, intervalDays = 7.0)
        ledger.scheduleTest(11, "{}", nextAtMs = now + DAY_MS, intervalDays = 7.0)
        ledger.recordNew(12, Provenance(BeliefSource.SAID))

        assertEquals(listOf(10), ledger.dueTests(now, limit = 10).map { it.memoryId })
        assertEquals(listOf(10, 11), ledger.dueTests(now + DAY_MS, limit = 10).map { it.memoryId })
        assertEquals(listOf(10), ledger.dueTests(now + DAY_MS, limit = 1).map { it.memoryId })
    }

    @Test
    fun `a hypercorrection is probed after a day and a week, then closes with re-test evidence`() = runBlocking {
        ledger.recordNew(13, Provenance(BeliefSource.SAID))
        ledger.startHypercorrection(13, revisionId = 77L, cue = "No, it's March 5", nowMs = now)

        val started = dao.getBelief(13)!!
        assertEquals(1, started.hyperStage)
        assertEquals(now + DAY_MS, started.hyperDueAt)
        assertEquals(77L, started.hyperRevisionId)
        assertEquals("No, it's March 5", BeliefLedger.hyperCueOf(started.metaJson))
        assertTrue(ledger.dueHypercorrections(now, limit = 10).isEmpty())
        assertEquals(listOf(13), ledger.dueHypercorrections(now + DAY_MS, limit = 10).map { it.memoryId })

        // A failed probe keeps the stage; the caller pins or raises importance, and it comes back in a day.
        ledger.advanceHypercorrection(13, passed = false, nowMs = now + DAY_MS)
        assertEquals(1, dao.getBelief(13)!!.hyperStage)
        assertEquals(now + 2 * DAY_MS, dao.getBelief(13)!!.hyperDueAt)

        ledger.advanceHypercorrection(13, passed = true, nowMs = now + 2 * DAY_MS)
        assertEquals(2, dao.getBelief(13)!!.hyperStage)
        assertEquals(now + 9 * DAY_MS, dao.getBelief(13)!!.hyperDueAt)

        ledger.advanceHypercorrection(13, passed = true, nowMs = now + 9 * DAY_MS)
        val done = dao.getBelief(13)!!
        assertEquals(0, done.hyperStage)
        assertNull(done.hyperDueAt)
        assertEquals(1, done.support)
        assertEquals(EvidenceChannel.RETEST, ledger.evidence(13).single().channel)
        assertEquals("No, it's March 5", BeliefLedger.hyperCueOf(done.metaJson))
    }

    @Test
    fun `labile, quiet and asked marks stick`() = runBlocking {
        ledger.recordNew(14, Provenance(BeliefSource.SAID))
        ledger.markLabile(14, now + 10 * HOUR_MS)
        ledger.markLabile(14, now + HOUR_MS)
        assertEquals("a later window is never shortened", now + 10 * HOUR_MS, dao.getBelief(14)!!.labileUntil)

        ledger.setQuiet(14, true)
        assertTrue(ledger.view(14)!!.quiet)
        ledger.setQuiet(14, false)
        assertFalse(ledger.view(14)!!.quiet)

        ledger.markAsked(14, nowMs = now + 5)
        assertEquals(now + 5, dao.getBelief(14)!!.askedAt)
    }

    @Test
    fun `views and evidence read newest first`() = runBlocking {
        ledger.recordNew(15, Provenance(BeliefSource.SAID, conversationId = "c1"))
        now += 10
        ledger.addEvidence(15, said("c2"))
        now += 10
        ledger.addEvidence(15, said("c3"))
        ledger.recordNew(16, Provenance(BeliefSource.INFERRED))

        assertEquals(listOf("said:c3", "said:c2", "said:c1"), ledger.evidence(15).map { it.independenceKey })
        assertEquals(listOf("said:c3"), ledger.evidence(15, limit = 1).map { it.independenceKey })
        val views = ledger.views(listOf(15, 16, 99))
        assertEquals(setOf(15, 16), views.keys)
        assertEquals(BeliefSource.INFERRED, views.getValue(16).source)
        assertEquals(0.50, views.getValue(16).confidence, EPS)
    }

    private companion object {
        const val EPS = 1e-9
        const val HOUR_MS = 60L * 60 * 1000
        const val DAY_MS = 24 * HOUR_MS
        /** 2026-11-22 12:00 UTC: midday, so a few days either side stay on distinct local days. */
        const val T0 = 1_795_348_800_000L
    }
}
