package me.rerere.rikkahub.subagent

import java.io.File
import me.rerere.rikkahub.data.agentrun.AgentRun
import me.rerere.rikkahub.data.agentrun.AgentRunKind
import me.rerere.rikkahub.data.agentrun.AgentRunStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit 2026-10-18 P1.3.6 - durable sub-agent visibility. The registry is in-memory, so a
 * process death used to lose every chip; the ledger row survived and boot recovery flipped it
 * to process_lost, but nothing told the parent chat which sub-agent was interrupted.
 */
class SubAgentRunRecoveryTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists() || File(dir, "settings.gradle").exists()) {
                return File(dir, relative)
            }
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    private fun run(
        kind: AgentRunKind,
        status: AgentRunStatus,
        updatedAtMs: Long,
    ) = AgentRun(
        id = "ledger-1",
        kind = kind.wire,
        domainId = "run-1",
        status = status.name,
        createdAtMs = 1_000L,
        updatedAtMs = updatedAtMs,
    )

    @Test
    fun `only recent process_lost sub-agent rows are recoverable`() {
        val now = 10_000_000L
        assertTrue(
            SubAgentRunRecovery.recoverable(
                listOf(run(AgentRunKind.SubAgent, AgentRunStatus.process_lost, now - 1_000)),
                now,
            ).size == 1,
        )
        assertTrue(
            "a different autonomous path is not a sub-agent",
            SubAgentRunRecovery.recoverable(
                listOf(run(AgentRunKind.Cron, AgentRunStatus.process_lost, now)),
                now,
            ).isEmpty(),
        )
        assertTrue(
            "only process_lost rows were stranded by this process",
            SubAgentRunRecovery.recoverable(
                listOf(run(AgentRunKind.SubAgent, AgentRunStatus.succeeded, now)),
                now,
            ).isEmpty(),
        )
        assertTrue(
            "old rows are outside the recovery window",
            SubAgentRunRecovery.recoverable(
                listOf(run(AgentRunKind.SubAgent, AgentRunStatus.process_lost, now - SubAgentRunRecovery.MAX_AGE_MS - 1)),
                now,
            ).isEmpty(),
        )
        assertEquals(
            "the window is inclusive at 24h",
            1,
            SubAgentRunRecovery.recoverable(
                listOf(run(AgentRunKind.SubAgent, AgentRunStatus.process_lost, now - SubAgentRunRecovery.MAX_AGE_MS)),
                now,
            ).size,
        )
    }

    @Test
    fun `recovered runs surface as cancelled chips in the parent chat`() {
        val source = repoFile(
            "app/src/main/java/me/rere/rikkahub/subagent/SubAgentRunRecovery.kt".replace("me/rere", "me/rerere"),
        ).readText().replace("\r\n", "\n")
        assertTrue("recovers into the registry", source.contains("registry.addPending("))
        assertTrue("terminal, never RUNNING", source.contains("status = SubAgentStatus.CANCELLED"))
        assertTrue("the reason is explicit", source.contains("process_lost: the app was killed"))
        assertTrue("parent chat id comes from the ledger", source.contains("parentChatId = row.parentRunId"))
        assertTrue("already-present runs are skipped", source.contains("registry.get(row.domainId) != null"))
        assertTrue("bounded ledger scan", source.contains("RECENT_LEDGER_ROWS"))

        val app = repoFile("app/src/main/java/me/rere/rikkahub/AxonApp.kt".replace("me/rere", "me/rerere")).readText().replace("\r\n", "\n")
        val bootRecovery = app.substringAfter("private fun runAgentRunBootRecovery()")
            .substringBefore("private fun sweepStrandedCronRunRows()")
        assertTrue("recovery runs after the ledger sweep", bootRecovery.contains("runRecovery()"))
        assertTrue(bootRecovery.contains("SubAgentRunRecovery.recoverInto("))
        assertTrue(
            "ordering: ledger flips stranded rows first, then chips are rebuilt",
            bootRecovery.indexOf("runRecovery()") < bootRecovery.indexOf("SubAgentRunRecovery.recoverInto("),
        )
    }

    @Test
    fun `aggregate caps meet the audit targets`() {
        // The cap tier already existed; pin it so a future edit cannot silently widen it.
        assertEquals(30, SubAgentDefaults.GLOBAL_CONCURRENCY_CAP)
        assertEquals(8, SubAgentDefaults.MAX_PER_ASSISTANT_CAP)
        assertEquals(30, SubAgentDefaults.MAX_MAX_TRIPS)
        assertEquals(12, SubAgentDefaults.DEFAULT_MAX_TRIPS)
    }
}
