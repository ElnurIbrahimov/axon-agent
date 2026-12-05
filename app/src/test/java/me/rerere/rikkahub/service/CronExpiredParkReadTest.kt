package me.rerere.rikkahub.service

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.ScheduledJobRunEntity
import me.rerere.rikkahub.data.repository.ScheduledJobRunRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Group E fix round 4, N9: a parked run whose row names a read it refused as not present keeps
 * that read when its approval expires, and ends failed, so the failure notification tells him the
 * job needs a read pin. A park with no such read still ends approval_expired. Real in-memory Room:
 * the outcome is decided in the expiry's SQL.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CronExpiredParkReadTest {

    private lateinit var db: AppDatabase
    private val read = "not_present: list_sms_inbox: a job reads this only with a read pin (job page › Allowed while you're away)"

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun parked(id: String, error: String) = ScheduledJobRunEntity(
        id = id,
        jobId = "job-1",
        mode = "llm",
        scheduledAtMs = 1_000L,
        startedAtMs = 1_000L,
        finishedAtMs = 2_000L,
        outcome = "awaiting_approval",
        conversationId = null,
        errorMessage = error,
    )

    @Test
    fun anExpiredParkKeepsTheReadItRefusedAndFails() = runBlocking {
        val runs = ScheduledJobRunRepository(db.scheduledJobRunDao())
        runs.insert(parked("run-1", "awaiting approval: termux_run_command; $read"))
        val notified = mutableListOf<String>()

        closeExpiredRun(runs, "run-1", nowMs = 90_000L) { notified += it.errorMessage.orEmpty() }

        val row = runs.getById("run-1")!!
        assertEquals("failed", row.outcome)
        assertEquals(90_000L, row.finishedAtMs)
        assertTrue(row.errorMessage, row.errorMessage!!.contains(read))
        assertTrue(row.errorMessage, row.errorMessage!!.contains("the parked approval expired before it was answered"))
        assertEquals("the failure notification names the read", listOf(row.errorMessage), notified)
    }

    /** Wave 2 (N9 cap): the expiry note never pushes the row's error past the 500 characters it keeps. */
    @Test
    fun anExpiredParkKeepsItsErrorWithinTheCap() = runBlocking {
        val runs = ScheduledJobRunRepository(db.scheduledJobRunDao())
        val full = ("awaiting approval: termux_run_command; $read; " + "x".repeat(500)).take(500)
        runs.insert(parked("run-5", full))

        closeExpiredRun(runs, "run-5", nowMs = 90_000L) { }

        val row = runs.getById("run-5")!!
        assertEquals("failed", row.outcome)
        assertTrue("${row.errorMessage!!.length} chars", row.errorMessage!!.length <= 500)
        assertTrue(row.errorMessage, row.errorMessage!!.contains(read))
    }

    @Test
    fun anExpiredParkWithNoReadIsApprovalExpiredAsBefore() = runBlocking {
        val runs = ScheduledJobRunRepository(db.scheduledJobRunDao())
        runs.insert(parked("run-2", "awaiting approval: termux_run_command"))
        val notified = mutableListOf<String>()

        closeExpiredRun(runs, "run-2", nowMs = 90_000L) { notified += it.id }

        val row = runs.getById("run-2")!!
        assertEquals("approval_expired", row.outcome)
        assertEquals("the parked approval expired before it was answered", row.errorMessage)
        assertTrue(notified.isEmpty())
    }

    /**
     * Fix round 5, N20: the worker's whole sweep for one park (closeExpiredPark, what
     * CronJobWorker calls): the failure notification is posted and the park's ledger row closes
     * failed, naming the read; a park with no read closes its ledger row cancelled.
     */
    @Test
    fun theWorkersSweepNotifiesAndClosesTheLedgerRowFailed() = runBlocking {
        val runs = ScheduledJobRunRepository(db.scheduledJobRunDao())
        val ledger = me.rerere.rikkahub.data.agentrun.AgentRunRepository(db.agentRunDao())
        runs.insert(parked("run-3", "awaiting approval: termux_run_command; $read"))
        ledger.open(me.rerere.rikkahub.data.agentrun.AgentRunKind.Cron, "job-1:1000", status = me.rerere.rikkahub.data.agentrun.AgentRunStatus.awaiting_approval)
        val notified = mutableListOf<String>()

        closeExpiredPark(runs, ledger, "run-3", nowMs = 90_000L) { notified += it.id }

        assertEquals(listOf("run-3"), notified)
        val entry = ledger.getByDomainId(me.rerere.rikkahub.data.agentrun.AgentRunKind.Cron, "job-1:1000").single()
        assertEquals("failed", entry.status)
        assertTrue(entry.lastError, entry.lastError!!.contains(read))
    }

    @Test
    fun theWorkersSweepClosesAParkWithNoReadCancelled() = runBlocking {
        val runs = ScheduledJobRunRepository(db.scheduledJobRunDao())
        val ledger = me.rerere.rikkahub.data.agentrun.AgentRunRepository(db.agentRunDao())
        runs.insert(parked("run-4", "awaiting approval: termux_run_command"))
        ledger.open(me.rerere.rikkahub.data.agentrun.AgentRunKind.Cron, "job-1:1000", status = me.rerere.rikkahub.data.agentrun.AgentRunStatus.awaiting_approval)
        val notified = mutableListOf<String>()

        closeExpiredPark(runs, ledger, "run-4", nowMs = 90_000L) { notified += it.id }

        assertTrue(notified.isEmpty())
        val entry = ledger.getByDomainId(me.rerere.rikkahub.data.agentrun.AgentRunKind.Cron, "job-1:1000").single()
        assertEquals("cancelled", entry.status)
        assertEquals("approval_expired", entry.lastError)
    }

    /**
     * Wave 2 (denied park): his Deny closes the run row and its ledger row the way an expiry does,
     * instead of leaving both at awaiting_approval. A park that refused a read as not present ends
     * failed and the failure notification names the read pin it needs; any other ends approval_denied.
     */
    @Test
    fun aDeniedParkThatRefusedAReadFailsAndSaysWhichPin() = runBlocking {
        val runs = ScheduledJobRunRepository(db.scheduledJobRunDao())
        val ledger = me.rerere.rikkahub.data.agentrun.AgentRunRepository(db.agentRunDao())
        runs.insert(parked("run-6", "awaiting approval: termux_run_command; $read"))
        ledger.open(me.rerere.rikkahub.data.agentrun.AgentRunKind.Cron, "job-1:1000", status = me.rerere.rikkahub.data.agentrun.AgentRunStatus.awaiting_approval)
        val notified = mutableListOf<String>()

        closeDeniedPark(runs, ledger, "run-6", nowMs = 90_000L) { notified += it.errorMessage.orEmpty() }

        val row = runs.getById("run-6")!!
        assertEquals("failed", row.outcome)
        assertEquals(90_000L, row.finishedAtMs)
        assertTrue(row.errorMessage, row.errorMessage!!.contains(read))
        assertTrue(row.errorMessage, row.errorMessage!!.contains("he denied the parked approval"))
        assertEquals("the failure notification names the read", listOf(row.errorMessage), notified)
        val entry = ledger.getByDomainId(me.rerere.rikkahub.data.agentrun.AgentRunKind.Cron, "job-1:1000").single()
        assertEquals("failed", entry.status)
        assertTrue(entry.lastError, entry.lastError!!.contains(read))
    }

    @Test
    fun aDeniedParkWithNoReadEndsDenied() = runBlocking {
        val runs = ScheduledJobRunRepository(db.scheduledJobRunDao())
        val ledger = me.rerere.rikkahub.data.agentrun.AgentRunRepository(db.agentRunDao())
        runs.insert(parked("run-7", "awaiting approval: termux_run_command"))
        ledger.open(me.rerere.rikkahub.data.agentrun.AgentRunKind.Cron, "job-1:1000", status = me.rerere.rikkahub.data.agentrun.AgentRunStatus.awaiting_approval)
        val notified = mutableListOf<String>()

        closeDeniedPark(runs, ledger, "run-7", nowMs = 90_000L) { notified += it.id }

        val row = runs.getById("run-7")!!
        assertEquals("approval_denied", row.outcome)
        assertEquals("he denied the parked approval", row.errorMessage)
        assertTrue(notified.isEmpty())
        val entry = ledger.getByDomainId(me.rerere.rikkahub.data.agentrun.AgentRunKind.Cron, "job-1:1000").single()
        assertEquals("cancelled", entry.status)
        assertEquals("approval_denied", entry.lastError)
        // A second tap (or the expiry sweep after it) changes nothing.
        closeExpiredPark(runs, ledger, "run-7", nowMs = 95_000L) { notified += it.id }
        assertEquals("approval_denied", runs.getById("run-7")!!.outcome)
    }

    /**
     * Wave 4 (legacy denied park): a park filed before approvals carried their run's id has no runId.
     * His Deny still finds the job's run waiting on it (same chat) and closes it.
     */
    @Test
    fun aDenyOnAParkWithNoRunIdClosesTheJobsWaitingRun() = runBlocking {
        val runs = ScheduledJobRunRepository(db.scheduledJobRunDao())
        runs.insert(parked("run-8", "awaiting approval: termux_run_command").copy(conversationId = "conv-1"))
        // Wave 6: the newest runs are another chat's and one another park already names, so the
        // chat filter and the exclusion both decide the pick.
        runs.insert(parked("run-9", "awaiting approval: termux_run_command").copy(conversationId = "conv-other", startedAtMs = 5_000L))
        runs.insert(parked("run-10", "awaiting approval: termux_run_command").copy(conversationId = "conv-1", startedAtMs = 4_000L))
        val legacy = me.rerere.rikkahub.data.db.entity.CronApprovalEntity(
            id = "a-legacy", jobId = "job-1", conversationId = "conv-1", toolName = "termux_run_command",
            argsJson = "{}", runId = null, createdAtMs = 1_000L, status = "parked",
        )

        val runId = parkedRunIdOf(legacy, runs, namedByOtherParks = setOf("run-10"))
        assertEquals("run-8", runId)
        closeDeniedPark(runs, me.rerere.rikkahub.data.agentrun.AgentRunRepository(db.agentRunDao()), runId!!, nowMs = 90_000L) { }
        assertEquals("approval_denied", runs.getById("run-8")!!.outcome)
        assertEquals("another chat's park is left alone", "awaiting_approval", runs.getById("run-9")!!.outcome)
        assertEquals("a linked park keeps its own run", "run-x", parkedRunIdOf(legacy.copy(runId = "run-x"), runs))
    }
}
