package me.rerere.rikkahub.data.forge

import me.rerere.rikkahub.data.agentrun.AgentRun
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Forge round - the miner is the deterministic half of the foundry; every number it emits
 * must be executable-verifiable against the input rows.
 */
class ForgeMinerTest {

    private fun run(
        id: String,
        kind: String = "cron",
        status: String = "succeeded",
        error: String? = null,
        createdMs: Long = 1_000L,
        startedMs: Long? = null,
        finishedMs: Long? = null,
    ) = AgentRun(
        id = id,
        kind = kind,
        domainId = "d-$id",
        status = status,
        createdAtMs = createdMs,
        updatedAtMs = createdMs,
        startedAtMs = startedMs,
        finishedAtMs = finishedMs,
        lastError = error,
    )

    @Test
    fun `empty ledger yields an empty digest`() {
        val digest = mineRuns(emptyList())
        assertEquals(0, digest.runCount)
        assertTrue(digest.byKind.isEmpty())
        assertTrue(digest.failureClusters.isEmpty())
        assertNull(digest.busiestKind)
    }

    @Test
    fun `counts group by kind and status`() {
        val digest = mineRuns(
            listOf(
                run("1", kind = "cron"),
                run("2", kind = "cron"),
                run("3", kind = "workflow", status = "failed", error = "BOOM: exploded"),
            )
        )
        assertEquals(3, digest.runCount)
        assertEquals(2, digest.byKind["cron"])
        assertEquals(1, digest.byKind["workflow"])
        assertEquals(2, digest.byStatus["succeeded"])
        assertEquals(1, digest.byStatus["failed"])
        assertEquals("cron", digest.busiestKind)
    }

    @Test
    fun `failure clusters normalize on the leading code`() {
        val digest = mineRuns(
            listOf(
                run("1", status = "failed", error = "TIMEOUT: web fetch exceeded 60s"),
                run("2", status = "failed", error = "timeout:  other run"),
                run("3", status = "failed", error = "NO_MODEL: none configured"),
                run("4", status = "failed", error = "A: x"),
                run("5", status = "failed", error = "B: x"),
            )
        )
        assertEquals(4, digest.failureClusters.size)
        assertEquals("timeout", digest.failureClusters.first().label)
        assertEquals(2, digest.failureClusters.first().count)
        assertTrue(digest.failureClusters.none { it.label.isBlank() })
    }

    @Test
    fun `cancelled runs are not failure signatures`() {
        val digest = mineRuns(
            listOf(
                run("1", status = "cancelled", error = "user cancelled"),
                run("2", status = "process_lost", error = "process_lost"),
            )
        )
        assertEquals(listOf("process_lost"), digest.failureClusters.map { it.label })
    }

    @Test
    fun `recent failures are bounded ordered newest first and truncated`() {
        val longError = "E: " + "x".repeat(500)
        val runs = (0 until 14).map { i ->
            run("$i", status = "failed", error = longError, createdMs = 100L + i)
        }
        val digest = mineRuns(runs)
        assertEquals(10, digest.recentFailures.size)
        assertEquals("13", digest.recentFailures.first().runId)
        assertTrue(digest.recentFailures.first().error.length <= 200)
    }

    @Test
    fun `slowest kind uses average completed wall clock`() {
        val digest = mineRuns(
            listOf(
                run("1", kind = "cron", startedMs = 0L, finishedMs = 1_000L),
                run("2", kind = "cron", startedMs = 0L, finishedMs = 3_000L),
                run("3", kind = "workflow", startedMs = 0L, finishedMs = 10_000L),
            )
        )
        assertEquals("workflow", digest.slowestKind)
    }

    @Test
    fun `summary includes counts and clusters`() {
        val digest = mineRuns(
            listOf(
                run("1", status = "failed", error = "TIMEOUT: x"),
            )
        )
        val summary = digest.summary()
        assertTrue(summary.contains("runs=1"))
        assertTrue(summary.contains("timeout"))
    }
}
