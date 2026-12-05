package me.rerere.rikkahub.data.ai.exec

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-10-29 P4 - the execution job ledger.
 *
 * These are the cases that make the ledger trustworthy rather than decorative: a record survives a
 * reload (the app is killed constantly on Android), retention never drops work that is still
 * running, and a corrupt file degrades to "no jobs" instead of taking the process down.
 */
class ExecJobStoreTest {

    // The store itself needs a Context for filesDir, and :app unit tests here are plain JUnit (no
    // Robolectric), so this file covers the parts that are pure - the retention rule and the model.
    // The wiring that feeds the store is pinned by ExecJobWiringTest instead of faked.

    private fun job(
        id: String,
        startedAtMs: Long,
        status: ExecStatus = ExecStatus.DONE,
        surface: ExecSurface = ExecSurface.TERMUX_ONESHOT,
    ) = ExecJob(
        id = id,
        surface = surface,
        command = "cmd-$id",
        startedAtMs = startedAtMs,
        status = status,
    )

    // ---- retention ----

    @Test
    fun retentionKeepsTheNewestTwenty() {
        val now = 1_000_000_000L
        val jobs = (1..25).map { n -> job("j$n", startedAtMs = now - (25 - n) * 1000L) }
        val kept = ExecRetention.keep(jobs, now)
        assertEquals(ExecRetention.MAX_JOBS, kept.size)
        assertTrue("newest first", kept.first().id == "j25")
        assertFalse("the oldest are the ones dropped", kept.any { it.id == "j1" })
    }

    @Test
    fun retentionKeepsARunningJobOfAnyAge() {
        val now = 1_000_000_000L
        val ancient = job("old", startedAtMs = now - 30L * 24 * 60 * 60 * 1000, status = ExecStatus.RUNNING)
        val kept = ExecRetention.keep(listOf(ancient), now)
        assertEquals(
            "dropping a running job would lose the only handle to live work",
            listOf("old"),
            kept.map { it.id },
        )
    }

    @Test
    fun retentionDropsFinishedWorkPastTheAgeWindow() {
        val now = 1_000_000_000L
        val stale = job("stale", startedAtMs = now - ExecRetention.MAX_AGE_MS - 1)
        val fresh = job("fresh", startedAtMs = now - 1000)
        assertEquals(listOf("fresh"), ExecRetention.keep(listOf(stale, fresh), now).map { it.id })
        assertEquals(listOf("stale"), ExecRetention.dropped(listOf(stale, fresh), now).map { it.id })
    }

    @Test
    fun droppedIsTheExactComplementOfKept() {
        val now = 1_000_000_000L
        val jobs = (1..30).map { n -> job("j$n", startedAtMs = now - n * 1000L) }
        val kept = ExecRetention.keep(jobs, now).map { it.id }.toSet()
        val dropped = ExecRetention.dropped(jobs, now).map { it.id }.toSet()
        assertTrue("no record may be both", kept.intersect(dropped).isEmpty())
        assertEquals(jobs.size, kept.size + dropped.size)
    }

    // ---- model ----

    @Test
    fun aTerminalStatusIsTerminal() {
        assertFalse(ExecStatus.RUNNING.terminal)
        assertTrue(listOf(ExecStatus.DONE, ExecStatus.FAILED, ExecStatus.STOPPED, ExecStatus.ORPHANED).all { it.terminal })
    }

    @Test
    fun theSummaryNamesTheSurfaceAndTheExit() {
        val failing = job("a", 1).copy(status = ExecStatus.FAILED, exitCode = 2, command = "./gradlew test")
        assertEquals("Termux: ./gradlew test (exit 2)", failing.summary)
    }

    @Test
    fun commandsAreCappedForStorage() {
        assertEquals(400, ExecJob.MAX_COMMAND_CHARS)
    }
}
