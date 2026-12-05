package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.db.entity.ScheduledJobRunEntity
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Ten-lens 2026-10-13 (L10 10-BG-01) - the cancellation heal must never overwrite a run
 * row that already reached a terminal state. The worker's tail re-arms the schedule with
 * ExistingWorkPolicy.REPLACE on its own work name, so WorkManager can cancel the still
 * finishing worker AFTER it wrote outcome='success'; the old heal rewrote that row to
 * 'cancelled' (breaking countSuccessful / runsSoFar) and dismissed the result chip.
 */
class CronJobWorkerCancelHealTest {

    private fun row(id: String, finishedAtMs: Long? = null) = ScheduledJobRunEntity(
        id = id,
        jobId = "j",
        mode = "llm",
        scheduledAtMs = 0L,
        startedAtMs = 0L,
        finishedAtMs = finishedAtMs,
        outcome = "success",
        conversationId = null,
        errorMessage = null,
    )

    @Test
    fun `the run's own still-in-flight row is healed`() {
        assertTrue(shouldHealCancelledRun(row("r1"), "r1"))
    }

    @Test
    fun `a finished row is never overwritten by a late cancellation`() {
        assertFalse(shouldHealCancelledRun(row("r1", finishedAtMs = 123L), "r1"))
    }

    @Test
    fun `another run's row and a missing row are not touched`() {
        assertFalse(shouldHealCancelledRun(row("other", finishedAtMs = null), "r1"))
        assertFalse(shouldHealCancelledRun(null, "r1"))
    }
}
