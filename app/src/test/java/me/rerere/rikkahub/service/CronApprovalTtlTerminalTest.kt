package me.rerere.rikkahub.service

import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.dao.CronApprovalDao
import me.rerere.rikkahub.data.db.entity.CronApprovalEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.junit.Test

/**
 * audit-2026-10-23 3.12 - TTL expiry used to flip only the `cron_approvals` row. The run row stayed
 * `awaiting_approval` WITH finishedAtMs set, which matched neither the stranded-run sweep (it looks
 * for unfinished rows) nor the awaiting filter: the UI showed "waiting for approval" indefinitely
 * and boot recovery eventually relabelled the run `process_lost`, blaming the process for a
 * decision the owner simply never made.
 *
 * expireStaleApprovals now also closes the run row it belonged to, and only that run.
 */
// Robolectric because the sweep logs its per-run failures through android.util.Log, which is not
// available in a plain JVM unit test.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class CronApprovalTtlTerminalTest {

    private fun approval(id: String, runId: String?, ageMs: Long, nowMs: Long = NOW): CronApprovalEntity =
        CronApprovalEntity(
            id = id,
            jobId = "job1",
            conversationId = "conv1",
            toolName = "shell_execute",
            argsJson = """{"command":"ls"}""",
            runId = runId,
            createdAtMs = nowMs - ageMs,
            status = "parked",
        )

    @Test
    fun `an expired approval closes its run row`() = runBlocking {
        val stale = approval("a1", runId = "run-1", ageMs = APPROVAL_TTL_MS + 1_000L)
        val dao = FakeApprovalDao(mutableListOf(stale))
        val closed = mutableListOf<String>()

        val expired = expireStaleApprovals(dao, nowMs = NOW) { runId -> closed += runId }

        assertEquals(1, expired)
        assertEquals(listOf("run-1"), closed)
    }

    @Test
    fun `a fresh approval closes nothing`() = runBlocking {
        val fresh = approval("a2", runId = "run-2", ageMs = 1_000L)
        val dao = FakeApprovalDao(mutableListOf(fresh))
        val closed = mutableListOf<String>()

        val expired = expireStaleApprovals(dao, nowMs = NOW) { runId -> closed += runId }

        assertEquals(0, expired)
        assertTrue("a live approval must not be retired", closed.isEmpty())
    }

    @Test
    fun `an approval with no run row closes nothing but still expires`() = runBlocking {
        val stale = approval("a3", runId = null, ageMs = APPROVAL_TTL_MS + 1_000L)
        val dao = FakeApprovalDao(mutableListOf(stale))
        val closed = mutableListOf<String>()

        val expired = expireStaleApprovals(dao, nowMs = NOW) { runId -> closed += runId }

        assertEquals(1, expired)
        assertTrue("nothing to close", closed.isEmpty())
    }

    @Test
    fun `a failing run update does not abort the sweep`() = runBlocking {
        val a = approval("a4", runId = "run-4", ageMs = APPROVAL_TTL_MS + 1_000L)
        val b = approval("a5", runId = "run-5", ageMs = APPROVAL_TTL_MS + 2_000L)
        val dao = FakeApprovalDao(mutableListOf(a, b))
        val closed = mutableListOf<String>()

        val expired = expireStaleApprovals(dao, nowMs = NOW) { runId ->
            if (runId == "run-4") error("db hiccup")
            closed += runId
        }

        assertEquals(2, expired)
        assertEquals("the second row is still closed", listOf("run-5"), closed)
    }

    private class FakeApprovalDao(
        private val rows: MutableList<CronApprovalEntity>,
    ) : CronApprovalDao {
        override suspend fun insert(approval: CronApprovalEntity) { rows += approval }
        override suspend fun getById(id: String) = rows.firstOrNull { it.id == id }
        override suspend fun parkedCountForJob(jobId: String) =
            rows.count { it.jobId == jobId && it.status == "parked" }
        override fun allParked() = kotlinx.coroutines.flow.flowOf(rows.filter { it.status == "parked" })
        override suspend fun approvedForJob(jobId: String) = rows.filter { it.jobId == jobId && it.status == "approved" }
        override suspend fun setStatus(id: String, status: String, resolvedAtMs: Long) {
            val i = rows.indexOfFirst { it.id == id }
            if (i >= 0) rows[i] = rows[i].copy(status = status, resolvedAtMs = resolvedAtMs)
        }
        override suspend fun expireParkedBefore(cutoffMs: Long, resolvedAtMs: Long): Int {
            var n = 0
            rows.replaceAll { row ->
                if (row.status == "parked" && row.createdAtMs < cutoffMs) {
                    n++
                    row.copy(status = "expired", resolvedAtMs = resolvedAtMs)
                } else row
            }
            return n
        }
        override suspend fun parkedBefore(cutoffMs: Long) =
            rows.filter { it.status == "parked" && it.createdAtMs < cutoffMs }
        override suspend fun deleteForConversation(conversationId: String) {
            rows.removeAll { it.conversationId == conversationId }
        }
    }

    private companion object {
        const val NOW = 1_000_000_000_000L
    }
}
