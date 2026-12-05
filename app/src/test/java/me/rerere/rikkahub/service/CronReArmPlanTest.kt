package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * deep-10 04-F1 - pure coverage for [reArmPlan], the shared re-arm planner used by the
 * replay / quiet-skip / concurrent-skip branches of CronJobWorker.doWork().
 */
class CronReArmPlanTest {

    private fun job(
        cron: String = "*/15 * * * *",
        lastRun: Long? = null,
    ) = ScheduledJobEntity(
        id = "j", name = "n", prompt = "p", assistantId = "a",
        scheduleType = "cron", cronExpression = cron, timezone = "UTC",
        lastRunAtMs = lastRun, enabled = true, createdAtMs = 0L,
    )

    @Test
    fun `future next run leaves the plan untouched`() {
        // 2023-11-14T22:15:00Z + 1s -> next */15 boundary is later, strictly future.
        val boundary = 1_700_000_100_000L
        val now = boundary + 1_000L
        val plan = reArmPlan(job(), scheduledAtMs = now, nowMs = now)
        assertEquals(null, plan.lastRunAtMs)
    }

    @Test
    fun `slot-at-boundary advances lastRunAtMs past the suppressed slot`() {
        // now == the exact 15-min boundary -> nextExecution(basis = now-1) is the same
        // boundary, i.e. not in the future; the plan must bump lastRunAtMs to the slot so
        // the replan cannot target it again.
        val boundary = 1_700_000_100_000L
        val plan = reArmPlan(job(), scheduledAtMs = boundary, nowMs = boundary)
        assertEquals(boundary, plan.lastRunAtMs)
        // Sanity: from a minute later the replanned fire is strictly in the future.
        val next = CronJobScheduler.nextRunMs(plan, boundary + 60_000L)
        assertTrue(next != null && next > boundary + 60_000L)
    }

    @Test
    fun `a cancelled once job keeps its slot, any other skip consumes it`() {
        val at = 1_700_000_100_000L
        val now = at + 60_000L
        val once = job().copy(scheduleType = "once", cronExpression = null, atUnixMs = at)

        val kept = reArmPlan(once, scheduledAtMs = at, nowMs = now, keepOnceSlot = true)
        assertEquals("the job never ran, so it fires again as soon as it can", at, CronJobScheduler.nextRunMs(kept, now))

        val consumed = reArmPlan(once, scheduledAtMs = at, nowMs = now)
        assertEquals(null, CronJobScheduler.nextRunMs(consumed, now))
    }

    @Test
    fun `keeping the slot only applies to once jobs`() {
        val boundary = 1_700_000_100_000L
        val plan = reArmPlan(job(), scheduledAtMs = boundary, nowMs = boundary, keepOnceSlot = true)
        assertEquals("a recurring job still moves past the slot", boundary, plan.lastRunAtMs)
    }

    @Test
    fun `advance never moves lastRunAtMs backwards`() {
        val boundary = 1_700_000_100_000L
        val newer = boundary + 60_000L
        val plan = reArmPlan(job(lastRun = newer), scheduledAtMs = boundary, nowMs = boundary)
        assertEquals(newer, plan.lastRunAtMs)
    }
}
