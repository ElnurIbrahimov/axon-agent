package me.rerere.rikkahub.service

import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.dao.ScheduledJobRunDao
import me.rerere.rikkahub.data.db.entity.ScheduledJobRunEntity
import me.rerere.rikkahub.data.repository.ScheduledJobRunRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Cron-ledger sweep (extracted from CronBootReceiver, now also run at every app start):
 * stranded rows flip to process_killed_replay; fresh or finished rows are untouched;
 * one aggregate notification per sweep.
 */
class CronRunSweepTest {

    private val now = 1_000_000_000L

    private fun row(
        id: String,
        jobId: String = "job-1",
        startedAtMs: Long,
        finishedAtMs: Long? = null,
        outcome: String = "success",
    ) = ScheduledJobRunEntity(
        id = id,
        jobId = jobId,
        mode = "llm",
        scheduledAtMs = startedAtMs,
        startedAtMs = startedAtMs,
        finishedAtMs = finishedAtMs,
        outcome = outcome,
    )

    private class FakeScheduledJobRunDao : ScheduledJobRunDao {
        val rows = mutableListOf<ScheduledJobRunEntity>()
        override suspend fun getById(id: String) = rows.firstOrNull { it.id == id }
        override suspend fun clearConversation(conversationId: String) {
            rows.replaceAll { if (it.conversationId == conversationId) it.copy(conversationId = null) else it }
        }
        override suspend fun setDelivery(id: String, delivery: String) {
            rows.replaceAll { if (it.id == id) it.copy(delivery = delivery) else it }
        }
        override suspend fun countDeliveredSince(sinceMs: Long): Int =
            rows.count { it.delivery == "sent" && (it.finishedAtMs ?: 0L) >= sinceMs }
        override suspend fun getRecent(jobId: String, limit: Int) =
            rows.filter { it.jobId == jobId }.sortedByDescending { it.startedAtMs }.take(limit)
        override fun observeRecent(jobId: String, limit: Int): kotlinx.coroutines.flow.Flow<List<ScheduledJobRunEntity>> =
            kotlinx.coroutines.flow.flowOf(rows.filter { it.jobId == jobId }.sortedByDescending { it.startedAtMs }.take(limit))
        override fun observeLastRealRuns(): kotlinx.coroutines.flow.Flow<List<me.rerere.rikkahub.data.db.dao.JobLastRun>> =
            kotlinx.coroutines.flow.flowOf(emptyList())
        override suspend fun recentAll(limit: Int) =
            rows.sortedByDescending { it.startedAtMs }.take(limit)
        override suspend fun getStranded(stalenessMs: Long) =
            rows.filter { it.finishedAtMs == null && it.startedAtMs < stalenessMs }
        override suspend fun insert(row: ScheduledJobRunEntity) {
            rows.removeAll { it.id == row.id }; rows.add(row)
        }
        override suspend fun update(row: ScheduledJobRunEntity) {
            rows.removeAll { it.id == row.id }; rows.add(row)
        }
        override suspend fun trim(jobId: String, keep: Int) { /* not exercised */ }
        override suspend fun deleteAllForJob(jobId: String) { rows.removeAll { it.jobId == jobId } }
        override suspend fun getMostRecent(jobId: String) =
            rows.filter { it.jobId == jobId }.maxByOrNull { it.startedAtMs }
        override suspend fun getForSlot(jobId: String, slotMs: Long) =
            rows.filter { it.jobId == jobId && it.scheduledAtMs == slotMs }.sortedByDescending { it.startedAtMs }
        override suspend fun latestSkippedSlotMs(jobId: String): Long? = null // not exercised
        override suspend fun countSuccessful(jobId: String) =
            rows.count { it.jobId == jobId && it.outcome == "success" && it.finishedAtMs != null }
        override suspend fun countStartedBetween(startMs: Long, endMs: Long): Int = 0
        override suspend fun countRealRunsSince(sinceMs: Long): Int = 0
        override suspend fun countStartedSince(jobId: String, sinceMs: Long): Int =
            rows.count {
                it.jobId == jobId && it.startedAtMs >= sinceMs &&
                    it.outcome !in setOf(
                        "concurrent_skip", "skipped_catchup", "skipped_daily_cap", "skipped_quiet", "skipped_paused",
                        "skipped_cap",
                    )
            }
        // audit-2026-10-23 3.12 - the TTL sweep closes the run behind an expired approval.
        override suspend fun expireAwaitingApproval(runId: String, resolvedAtMs: Long): Int {
            val i = rows.indexOfFirst { it.id == runId && it.outcome == "awaiting_approval" }
            if (i < 0) return 0
            rows[i] = rows[i].copy(
                outcome = "approval_expired",
                finishedAtMs = resolvedAtMs,
                errorMessage = "the parked approval expired before it was answered",
            )
            return 1
        }

        override suspend fun denyAwaitingApproval(runId: String, resolvedAtMs: Long): Int {
            val i = rows.indexOfFirst { it.id == runId && it.outcome == "awaiting_approval" }
            if (i < 0) return 0
            rows[i] = rows[i].copy(outcome = "approval_denied", finishedAtMs = resolvedAtMs, errorMessage = "he denied the parked approval")
            return 1
        }
    }

    @Test
    fun `sweep flips stranded rows to process_killed_replay`() = runBlocking {
        val dao = FakeScheduledJobRunDao()
        dao.rows += row("a", startedAtMs = now - CronRunSweep.STALENESS_MS - 1)
        val runRepo = ScheduledJobRunRepository(dao)

        val flipped = CronRunSweep.sweep(runRepo, nowMs = now)

        assertEquals(1, flipped.size)
        val stored = dao.rows.single { it.id == "a" }
        assertEquals("process_killed_replay", stored.outcome)
        assertEquals(now, stored.finishedAtMs)
        assertEquals("worker terminated mid-execute", stored.errorMessage)
    }

    @Test
    fun `a run still going in this process is never flipped, however old`() = runBlocking {
        val dao = FakeScheduledJobRunDao()
        dao.rows += row("live", startedAtMs = now - 3 * CronRunSweep.STALENESS_MS)
        dao.rows += row("dead", startedAtMs = now - 3 * CronRunSweep.STALENESS_MS)
        val runRepo = ScheduledJobRunRepository(dao)
        LiveWork.register(LiveWork.Kind.CRON_RUN, "live")
        try {
            val flipped = CronRunSweep.sweep(runRepo, nowMs = now)

            assertEquals(listOf("dead"), flipped.map { it.id })
            assertEquals(null, dao.rows.single { it.id == "live" }.finishedAtMs)
        } finally {
            LiveWork.unregister(LiveWork.Kind.CRON_RUN, "live")
        }
    }

    @Test
    fun `sweep leaves fresh running rows and finished rows untouched`() = runBlocking {
        val dao = FakeScheduledJobRunDao()
        dao.rows += row("fresh", startedAtMs = now - 60_000)                     // in flight
        dao.rows += row("done", startedAtMs = now - CronRunSweep.STALENESS_MS - 1,
            finishedAtMs = now - 10_000, outcome = "success")
        val runRepo = ScheduledJobRunRepository(dao)

        val flipped = CronRunSweep.sweep(runRepo, nowMs = now)

        assertTrue(flipped.isEmpty())
        assertNull(dao.rows.single { it.id == "fresh" }.finishedAtMs)
        assertEquals("success", dao.rows.single { it.id == "done" }.outcome)
    }

    @Test
    fun `sweep is idempotent`() = runBlocking {
        val dao = FakeScheduledJobRunDao()
        dao.rows += row("a", startedAtMs = now - CronRunSweep.STALENESS_MS - 1)
        val runRepo = ScheduledJobRunRepository(dao)

        assertEquals(1, CronRunSweep.sweep(runRepo, nowMs = now).size)
        assertTrue(CronRunSweep.sweep(runRepo, nowMs = now).isEmpty())
    }

    @Test
    fun `sweepWith cancels the chip per row and posts one aggregate notification`() = runBlocking {
        val dao = FakeScheduledJobRunDao()
        dao.rows += row("a", startedAtMs = now - CronRunSweep.STALENESS_MS - 1)
        dao.rows += row("b", jobId = "job-2", startedAtMs = now - CronRunSweep.STALENESS_MS - 1)
        val runRepo = ScheduledJobRunRepository(dao)
        val cancelled = mutableListOf<Int>()
        var notified: Pair<String, String>? = null

        val count = CronRunSweep.sweepWith(
            runRepo = runRepo,
            jobName = { id -> if (id == "job-1") "Nightly" else "Morning" },
            cancelChip = { cancelled += it },
            notify = { t, b -> notified = t to b },
            nowMs = now,
        )

        assertEquals(2, count)
        assertEquals(listOf("job-1".hashCode(), "job-2".hashCode()), cancelled)
        assertEquals("2 scheduled jobs interrupted", notified?.first)
        assertEquals("Nightly, Morning", notified?.second)
    }

    @Test
    fun `sweepWith with nothing stranded makes no calls`() = runBlocking {
        val dao = FakeScheduledJobRunDao()
        val runRepo = ScheduledJobRunRepository(dao)
        val cancelled = mutableListOf<Int>()
        var notified = false

        val count = CronRunSweep.sweepWith(
            runRepo = runRepo,
            jobName = { null },
            cancelChip = { cancelled += it },
            notify = { _, _ -> notified = true },
            nowMs = now,
        )

        assertEquals(0, count)
        assertTrue(cancelled.isEmpty())
        assertEquals(false, notified)
    }

    @Test
    fun `countSuccessful ignores unfinished optimistic rows`() = runBlocking {
        // Ten-lens 2026-10-11 L8-04 - a run killed mid-execute leaves the optimistic
        // outcome='success' row with finishedAtMs=null; it must not consume a max_runs slot.
        val dao = FakeScheduledJobRunDao()
        dao.rows += row("optimistic", startedAtMs = now - 60_000)              // unfinished
        dao.rows += row("done", startedAtMs = now - 120_000, finishedAtMs = now - 110_000)
        val runRepo = ScheduledJobRunRepository(dao)

        assertEquals(1, runRepo.countSuccessful("job-1"))
    }
}
