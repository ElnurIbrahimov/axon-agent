package me.rerere.rikkahub.data.agentrun

import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.testsupport.SourcePin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * audit-2026-10-27 phase 2 - the run ledger must not lie about a parked or aborted run.
 *
 * Three survivors of the old code are pinned here:
 *  1. a parked run is NOT terminal, so `markTerminal` drops the write and the row stays
 *     `running` until boot recovery calls it a crash (`process_lost`);
 *  2. the TTL sweep closed only the domain row, never the ledger row it had opened;
 *  3. an app-side Stop clears the generation job without cancelling the pumping coroutine,
 *     and two of the three pumps reported that as success.
 *
 * The first two are exercised against [FakeAgentRunDao]; the third is a source pin because the
 * pumps are Hilt services/workers that `:app` cannot construct under a JVM test (no Robolectric).
 */
class AgentRunLedgerTruthTest {

    private fun repo() = AgentRunRepository(FakeAgentRunDao())

    @Test
    fun `a parked run is in flight, not terminal`() = runBlocking {
        val repo = repo()
        val id = repo.open(AgentRunKind.Cron, domainId = "job-1:1000")

        repo.setStatus(id, AgentRunStatus.awaiting_approval, "awaiting approval: send_sms")

        val row = repo.getById(id)!!
        assertEquals(AgentRunStatus.awaiting_approval.name, row.status)
        assertNull("a parked run has not finished", row.finishedAtMs)
        assertTrue(
            "the run board must show the park as in flight",
            repo.findInFlight().any { it.id == id },
        )
        assertEquals("awaiting approval: send_sms", row.lastError)
    }

    @Test
    fun `markTerminal still refuses a non-terminal status`() = runBlocking {
        // The guard that made the park unreachable. Kept on purpose: the fix is to call
        // setStatus for a park, not to let markTerminal write a non-terminal state.
        val repo = repo()
        val id = repo.open(AgentRunKind.Cron, domainId = "job-2:1000")

        repo.markTerminal(id, AgentRunStatus.awaiting_approval, "parked")

        val row = repo.getById(id)!!
        assertEquals(AgentRunStatus.running.name, row.status)
        assertNull(row.finishedAtMs)
    }

    @Test
    fun `an expired approval closes the ledger row it opened`() = runBlocking {
        val repo = repo()
        val id = repo.open(AgentRunKind.Cron, domainId = "job-3:5000")
        repo.setStatus(id, AgentRunStatus.awaiting_approval, "awaiting approval: ssh_exec")

        repo.closeByDomain(AgentRunKind.Cron, "job-3:5000", AgentRunStatus.cancelled, "approval_expired")

        val row = repo.getById(id)!!
        assertEquals(AgentRunStatus.cancelled.name, row.status)
        assertNotNull("the expiry must stamp finished_at", row.finishedAtMs)
        assertEquals("approval_expired", row.lastError)
    }

    @Test
    fun `closeByDomain never overwrites a finished row`() = runBlocking {
        val repo = repo()
        val id = repo.open(AgentRunKind.Cron, domainId = "job-4:7000")
        repo.markTerminal(id, AgentRunStatus.succeeded)

        repo.closeByDomain(AgentRunKind.Cron, "job-4:7000", AgentRunStatus.cancelled, "approval_expired")

        assertEquals(AgentRunStatus.succeeded.name, repo.getById(id)!!.status)
    }

    @Test
    fun `the cron park uses setStatus and the stop pumps read the stop marker`() {
        val cron = SourcePin.text("app/src/main/java/me/rerere/rikkahub/service/CronJobWorker.kt")
        assertTrue(
            "CronJobWorker must park with setStatus(awaiting_approval)",
            cron.contains("agentRunRepo.setStatus(") &&
                cron.contains("status = AgentRunStatus.awaiting_approval"),
        )
        markTerminalBlocks(cron).forEach { block ->
            assertTrue(
                "a park must never reach markTerminal - it silently drops a non-terminal status",
                !block.contains("awaiting_approval"),
            )
        }

        listOf(
            "app/src/main/java/me/rerere/rikkahub/automation/ExternalAutomationDispatcher.kt",
            "app/src/main/java/me/rerere/rikkahub/service/TelegramBotService.kt",
        ).forEach { path ->
            val text = SourcePin.text(path)
            assertTrue(
                "$path must distinguish a user stop from a completed turn",
                text.contains("STOP_REASON_CANCELLED"),
            )
        }
        // The callback sends the documented "cancelled" (it used to send "aborted").
        assertTrue(
            "the external callback must report a stopped run as cancelled",
            SourcePin.contains(
                SourcePin.text("app/src/main/java/me/rerere/rikkahub/automation/ExternalAutomationDispatcher.kt"),
                "CANCELLED(\"cancelled\")",
            ),
        )
    }

    /** Every `markTerminal(` call site with a bounded slice of its arguments. */
    private fun markTerminalBlocks(source: String): List<String> {
        val out = mutableListOf<String>()
        var index = source.indexOf("markTerminal(")
        while (index >= 0) {
            out += source.substring(index, minOf(index + 400, source.length))
            index = source.indexOf("markTerminal(", index + 1)
        }
        return out
    }
}
