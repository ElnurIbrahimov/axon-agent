package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-10-29 - removing the check-in must not leave its cron row behind.
 *
 * A deleted feature whose job row survives is worse than the feature: it keeps firing until he
 * finds and deletes it on the Scheduled jobs page. These cases pin what the boot cleanup considers stale, and - just as important -
 * what it leaves alone.
 */
class CompanionCheckInCleanupTest {

    private fun job(id: String, tags: String? = null, name: String = id) = ScheduledJobEntity(
        id = id,
        name = name,
        prompt = "p",
        assistantId = "a",
        scheduleType = "cron",
        enabled = true,
        createdAtMs = 0,
        mode = "llm",
        cronExpression = "0 9 * * *",
        catchup = "skip",
        tags = tags,
    )

    @Test
    fun `the stable id prefix is stale`() {
        val ids = CompanionCheckInCleanup.staleJobIds(
            listOf(job("companion-checkin-assistant-1"), job("daily-report")),
        )
        assertEquals(listOf("companion-checkin-assistant-1"), ids)
    }

    @Test
    fun `a tag-matched row from an older version is stale too`() {
        // Rows written before the stable id existed were recognized by this tag. Missing them would
        // leave exactly the longest-running check-ins alive.
        val ids = CompanionCheckInCleanup.staleJobIds(listOf(job("job-7", tags = "companion", name = "Companion check-in")))
        assertEquals(listOf("job-7"), ids)
    }

    @Test
    fun `a job he tags companion himself stays`() {
        // Only the old check-in had both the tag and its name; his own "companion" job is his.
        val ids = CompanionCheckInCleanup.staleJobIds(
            listOf(
                job("job-8", tags = "companion", name = "Evening walk with Dana"),
                job("job-9", tags = "work, companion", name = "Weekly companion notes"),
            ),
        )
        assertTrue(ids.isEmpty())
    }

    @Test
    fun `other jobs are untouched`() {
        val jobs = listOf(
            job("daily-brief"),
            job("cron-123", tags = "brief"),
            job("workflow-run", tags = "workflow"),
        )
        assertTrue(CompanionCheckInCleanup.staleJobIds(jobs).isEmpty())
    }

    @Test
    fun `the tag match is exact, not a prefix`() {
        // "companionship-report" is a user's own job; a substring match would delete it.
        val ids = CompanionCheckInCleanup.staleJobIds(
            listOf(job("mine", tags = "companionship")),
        )
        assertTrue(ids.isEmpty())
    }
}
