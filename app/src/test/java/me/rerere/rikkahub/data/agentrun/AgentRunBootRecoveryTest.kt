package me.rerere.rikkahub.data.agentrun

import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.dao.FakeResearchRunDao
import me.rerere.rikkahub.data.db.entity.ResearchRunEntity
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Phase 24 — JVM unit tests for the boot-recovery sweep logic.
 *
 * [AgentRunBootRecovery] takes an injectable `notifyStranded` sink — the production
 * constructor wires it to a real Android notification, but the primary constructor lets a
 * JVM test pass a capturing lambda. We assert on the count flipped, the resulting ledger
 * state, and that the notifier fires exactly once with the stranded rows.
 */
class AgentRunBootRecoveryTest {

    private val now = System.currentTimeMillis()
    private val stale = now - AgentRunDefaults.STRANDED_THRESHOLD_MS - 60_000L
    private val fresh = now - 5_000L

    private var notifiedWith: List<AgentRun>? = null
    private var notifyCount = 0

    private fun recovery(
        repo: AgentRunRepository,
        processStartMs: Long = now,
        researchDao: FakeResearchRunDao? = null,
    ): AgentRunBootRecovery =
        AgentRunBootRecovery(repo, { stranded ->
            notifyCount++
            notifiedWith = stranded
        }, processStartMs = processStartMs, researchRunDao = researchDao)

    @Test
    fun `stranded running rows older than the threshold are flipped to process_lost`() = runBlocking {
        val dao = FakeAgentRunDao()
        val repo = AgentRunRepository(dao)
        // A genuinely stranded run: running, not touched in over 30 minutes.
        dao.insert(
            runRow(id = "stranded-1", status = AgentRunStatus.running, updatedAtMs = stale)
        )
        dao.insert(
            // A parked approval is stranded only past the approval's own 24 h.
            runRow(id = "stranded-2", status = AgentRunStatus.awaiting_approval, updatedAtMs = now - me.rerere.rikkahub.service.APPROVAL_TTL_MS - 60_000L)
        )

        val flipped = recovery(repo).runRecovery()

        assertEquals(2, flipped)
        assertEquals(AgentRunStatus.process_lost.name, repo.getById("stranded-1")!!.status)
        assertEquals(AgentRunStatus.process_lost.name, repo.getById("stranded-2")!!.status)
        // Exactly ONE aggregate notification for the whole sweep — no per-row storm.
        assertEquals("exactly one aggregate notification", 1, notifyCount)
        assertEquals(2, notifiedWith!!.size)
    }

    @Test
    fun `a ledger row this process opened is never stranded while it runs`() = runBlocking {
        val dao = FakeAgentRunDao()
        val repo = AgentRunRepository(dao)
        // Opened by this process (registered live), then not touched for over 30 minutes: a long
        // cron or research run. The launch sweep runs at the first foreground, maybe hours later.
        val liveId = repo.open(AgentRunKind.Cron, "job:slot")
        dao.insert(dao.getById(liveId)!!.copy(updatedAtMs = stale))

        val flipped = recovery(repo, processStartMs = stale - 1).runRecovery()

        assertEquals(0, flipped)
        assertEquals(AgentRunStatus.running.name, repo.getById(liveId)!!.status)
        repo.markTerminal(liveId, AgentRunStatus.succeeded)
    }

    @Test
    fun `fresh running rows from a previous process ARE swept at boot`() = runBlocking {
        val dao = FakeAgentRunDao()
        val repo = AgentRunRepository(dao)
        // Phase 8.5 - `running` is never resumable after process death: a run last
        // touched BEFORE this process started is stranded even when recent.
        dao.insert(runRow(id = "prev-proc", status = AgentRunStatus.running, updatedAtMs = fresh))

        val flipped = recovery(repo, processStartMs = now).runRecovery()

        assertEquals(1, flipped)
        assertEquals(AgentRunStatus.process_lost.name, repo.getById("prev-proc")!!.status)
    }

    @Test
    fun `rows touched after process start are never swept`() = runBlocking {
        val dao = FakeAgentRunDao()
        val repo = AgentRunRepository(dao)
        // This process already touched the row (updatedAt >= processStart): it is live.
        dao.insert(runRow(id = "live-1", status = AgentRunStatus.running, updatedAtMs = fresh))

        val flipped = recovery(repo, processStartMs = now - 60_000L).runRecovery()

        assertEquals(0, flipped)
        assertEquals(AgentRunStatus.running.name, repo.getById("live-1")!!.status)
        assertEquals("no notification when nothing was flipped", 0, notifyCount)
    }

    @Test
    fun `fresh awaiting-approval rows stay resumable`() = runBlocking {
        val dao = FakeAgentRunDao()
        val repo = AgentRunRepository(dao)
        // awaiting_approval is legitimately resumable after a restart (user approval),
        // so the pre-boot-running rule must NOT touch a fresh one.
        dao.insert(runRow(id = "await", status = AgentRunStatus.awaiting_approval, updatedAtMs = fresh))

        val flipped = recovery(repo, processStartMs = now).runRecovery()

        assertEquals(0, flipped)
        assertEquals(AgentRunStatus.awaiting_approval.name, repo.getById("await")!!.status)
    }

    @Test
    fun `terminal rows are never touched`() = runBlocking {
        val dao = FakeAgentRunDao()
        val repo = AgentRunRepository(dao)
        dao.insert(runRow(id = "done-1", status = AgentRunStatus.succeeded, updatedAtMs = stale))
        dao.insert(runRow(id = "done-2", status = AgentRunStatus.failed, updatedAtMs = stale))

        val flipped = recovery(repo).runRecovery()

        assertEquals(0, flipped)
        assertEquals(AgentRunStatus.succeeded.name, repo.getById("done-1")!!.status)
        assertEquals(AgentRunStatus.failed.name, repo.getById("done-2")!!.status)
    }

    @Test
    fun `recovery on an empty ledger flips nothing`() = runBlocking {
        val flipped = recovery(AgentRunRepository(FakeAgentRunDao())).runRecovery()
        assertEquals(0, flipped)
    }

    @Test
    fun `boot recovery flips research rows stuck on running`() = runBlocking {
        val researchDao = FakeResearchRunDao()
        researchDao.insert(
            ResearchRunEntity(
                id = "research-running",
                question = "Q",
                status = ResearchRunEntity.STATUS_RUNNING,
                conversationId = "conv-1",
                createdAt = stale,
                updatedAt = stale,
            ),
        )
        researchDao.insert(
            ResearchRunEntity(
                id = "research-done",
                question = "Q2",
                status = "succeeded",
                createdAt = stale,
                updatedAt = stale,
            ),
        )

        val flipped = recovery(AgentRunRepository(FakeAgentRunDao()), researchDao = researchDao).runRecovery()

        // Ten-lens 05-P2: research rows are swept independently of the ledger count.
        assertEquals(0, flipped)
        val running = researchDao.snapshot().first { it.id == "research-running" }
        assertEquals("failed", running.status)
        assertEquals("interrupted", running.error)
        val done = researchDao.snapshot().first { it.id == "research-done" }
        assertEquals("succeeded", done.status)
    }

    @Test
    fun `mixed ledger - only the stale in-flight rows flip`() = runBlocking {
        val dao = FakeAgentRunDao()
        val repo = AgentRunRepository(dao)
        dao.insert(runRow(id = "stranded", status = AgentRunStatus.running, updatedAtMs = stale))
        dao.insert(runRow(id = "live", status = AgentRunStatus.running, updatedAtMs = fresh))
        dao.insert(runRow(id = "done", status = AgentRunStatus.succeeded, updatedAtMs = stale))
        dao.insert(runRow(id = "queued-stale", status = AgentRunStatus.queued, updatedAtMs = stale))

        // processStartMs in the past so `live` (touched after it) is genuinely live.
        val flipped = recovery(repo, processStartMs = now - 60_000L).runRecovery()

        assertEquals(2, flipped)
        assertEquals(AgentRunStatus.process_lost.name, repo.getById("stranded")!!.status)
        assertEquals(AgentRunStatus.process_lost.name, repo.getById("queued-stale")!!.status)
        assertEquals(AgentRunStatus.running.name, repo.getById("live")!!.status)
        assertEquals(AgentRunStatus.succeeded.name, repo.getById("done")!!.status)
    }

    private fun runRow(id: String, status: AgentRunStatus, updatedAtMs: Long): AgentRun =
        AgentRun(
            id = id,
            kind = AgentRunKind.Cron.wire,
            domainId = "domain-$id",
            parentRunId = null,
            status = status.name,
            createdAtMs = updatedAtMs,
            updatedAtMs = updatedAtMs,
            startedAtMs = if (status == AgentRunStatus.queued) null else updatedAtMs,
            finishedAtMs = if (status.isTerminal) updatedAtMs else null,
            lastError = null,
            metadataJson = null,
        )

    @Test
    fun `a research run the system paused is kept for its rerun`() = runBlocking {
        // R6.D7: boot recovery failed every running row, a paused one waiting for WorkManager too.
        val researchDao = FakeResearchRunDao()
        val recent = System.currentTimeMillis() - 60_000
        researchDao.insert(
            ResearchRunEntity(
                id = "research-paused",
                question = "Q",
                status = ResearchRunEntity.STATUS_RUNNING,
                stage = "paused",
                createdAt = recent,
                updatedAt = recent,
            ),
        )

        recovery(AgentRunRepository(FakeAgentRunDao()), researchDao = researchDao).runRecovery()

        assertEquals(ResearchRunEntity.STATUS_RUNNING, researchDao.snapshot().first { it.id == "research-paused" }.status)
    }

    @Test
    fun `a run waiting an hour for its approval is not reported as a crash`() = runBlocking {
        // R7.7: past the 30-minute stranded age a parked approval was flipped to process_lost.
        val dao = FakeAgentRunDao()
        val repo = AgentRunRepository(dao)
        dao.insert(runRow(id = "parked", status = AgentRunStatus.awaiting_approval, updatedAtMs = now - 60 * 60_000L))

        recovery(repo).runRecovery()

        assertEquals(AgentRunStatus.awaiting_approval.name, repo.getById("parked")!!.status)
    }
}
