package me.rerere.rikkahub.data.background

import me.rerere.rikkahub.data.db.entity.ScheduledJobRunEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The background-health page says how late each job ran and how many runs it missed. */
class BackgroundHealthTest {

    private val minute = 60_000L
    private var n = 0

    private fun run(job: String, lateMinutes: Long, outcome: String = "success", at: Long = 100 * minute) =
        ScheduledJobRunEntity(
            id = "r${n++}",
            jobId = job,
            mode = "llm",
            scheduledAtMs = at,
            startedAtMs = at + lateMinutes * minute,
            outcome = outcome,
        )

    @Test
    fun `late and missed runs are counted per job, the worst job first`() {
        val timings = jobTimings(
            listOf(
                run("news", 1), run("news", 2), run("news", 40),
                run("backup", 0), run("backup", 0, outcome = "skipped_catchup"),
                run("tidy", 0), run("tidy", 3, outcome = "concurrent_skip"), run("tidy", 50, outcome = "skipped_quiet"),
                run("old", 90, at = 0L),
            ),
            sinceMs = 50 * minute,
        )
        assertEquals(listOf("news", "backup", "tidy"), timings.map { it.jobId })
        val news = timings[0]
        assertEquals(3, news.runs)
        assertEquals(1, news.late)
        assertEquals(2 * minute, news.medianLateMs)
        assertEquals(40 * minute, news.worstLateMs)
        val backup = timings[1]
        assertEquals(1, backup.missed)
        assertEquals(0, backup.late)
        assertEquals("skips by design are left out", 1, timings[2].runs)
    }

    @Test
    fun `a run he approved is not a missed one`() {
        val timing = jobTimings(listOf(run("backup", 0, outcome = "approval_granted"), run("backup", 0)), sinceMs = 0L).single()
        assertEquals(2, timing.runs)
        assertEquals(0, timing.missed)
        assertEquals(0, timing.late)
    }

    @Test
    fun `a run that timed out was late and missed`() {
        val timing = jobTimings(listOf(run("big", 20, outcome = "timed_out")), sinceMs = 0L).single()
        assertEquals(1, timing.missed)
        assertEquals(1, timing.late)
    }

    @Test
    fun `standby buckets map from Android's numbers`() {
        assertEquals(StandbyBucket.ACTIVE, StandbyBucket.fromBucket(10))
        assertEquals(StandbyBucket.WORKING_SET, StandbyBucket.fromBucket(20))
        assertEquals(StandbyBucket.RARE, StandbyBucket.fromBucket(40))
        assertEquals(StandbyBucket.RESTRICTED, StandbyBucket.fromBucket(45))
        assertEquals(StandbyBucket.UNKNOWN, StandbyBucket.fromBucket(null))
        assertTrue(StandbyBucket.FREQUENT.healthy)
        assertFalse(StandbyBucket.RARE.healthy)
    }
}
