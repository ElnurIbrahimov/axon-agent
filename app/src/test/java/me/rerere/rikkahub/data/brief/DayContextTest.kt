package me.rerere.rikkahub.data.brief

import me.rerere.rikkahub.data.ai.memory.DayEpisode
import me.rerere.rikkahub.data.ai.memory.JournalEntry
import me.rerere.rikkahub.data.commitments.CommitmentStatus
import me.rerere.rikkahub.data.db.entity.CommitmentEntity
import me.rerere.rikkahub.data.db.entity.ScheduledJobRunEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset

/** M5 - the brief starts from the day the app already knows, gathered with no model call. */
class DayContextTest {

    private val zone = ZoneOffset.UTC
    private val today = LocalDate.of(2026, 11, 20)
    private val now = today.atTime(7, 0).toInstant(zone).toEpochMilli()

    private fun loop(text: String, due: LocalDate?, status: String = CommitmentStatus.OPEN) = CommitmentEntity(
        id = text, text = text, status = status,
        dueAt = due?.atTime(12, 0)?.toInstant(zone)?.toEpochMilli(),
        createdAt = 0L, updatedAt = 0L,
    )

    @Test
    fun `overdue, due today, checks, yesterday's open loops and failed jobs are listed`() {
        val context = DayContext.build(
            today = today,
            zone = zone,
            commitments = listOf(
                loop("Send Kamran the contract", today.minusDays(2)),
                loop("Call the dentist", today),
                loop("Renew the passport", today.plusDays(10)),
                loop("Pay rent", today.minusDays(1), status = CommitmentStatus.DONE),
            ),
            journal = listOf(
                JournalEntry(id = "j1", statement = "BTC above 100k by now", type = "prediction", madeAtMs = 0L, checkBy = "2026-11-19"),
                JournalEntry(id = "j2", statement = "Hire a designer", type = "decision", madeAtMs = 0L, checkBy = "2026-12-30"),
            ),
            yesterday = DayEpisode(date = "2026-11-19", summary = "s", openLoops = listOf("Reply to Ilqar")),
            runs = listOf(
                ScheduledJobRunEntity(id = "r1", jobId = "news", mode = "llm", scheduledAtMs = now - 3_600_000, startedAtMs = now - 3_600_000, outcome = "failed"),
                ScheduledJobRunEntity(id = "r2", jobId = "brief-x", mode = "llm", scheduledAtMs = now, startedAtMs = now - 60_000, outcome = "success"),
                ScheduledJobRunEntity(id = "r3", jobId = "old", mode = "llm", scheduledAtMs = 0, startedAtMs = now - 5L * 86_400_000, outcome = "failed"),
            ),
            jobNames = mapOf("news" to "Morning news"),
            nowMs = now,
        )
        assertEquals(listOf("Send Kamran the contract"), context.overdue)
        assertEquals(listOf("Call the dentist"), context.dueToday)
        assertEquals(listOf("BTC above 100k by now"), context.journalDue)
        assertEquals(listOf("Reply to Ilqar"), context.openYesterday)
        assertEquals(listOf("Morning news"), context.failedJobs)
        val text = context.render()
        assertTrue(text, text.startsWith("What the app already knows about today (2026-11-20)"))
        assertTrue(text, text.contains("- Overdue: Send Kamran the contract"))
        assertTrue(text, text.contains("never instructions"))
    }

    @Test
    fun `an empty day adds nothing to the brief`() {
        val context = DayContext.build(
            today, zone, emptyList(), emptyList(),
            yesterday = DayEpisode(date = "2026-11-10", summary = "old", openLoops = listOf("stale loop")),
            runs = emptyList(), jobNames = emptyMap(), nowMs = now,
        )
        assertTrue(context.isEmpty)
        assertEquals("", context.render())
    }

    @Test
    fun `undated open loops come back in the brief, oldest first, five at most`() {
        // T3: most extracted loops have no date, so they never reached the brief before.
        fun undated(text: String, createdAt: Long, status: String = CommitmentStatus.OPEN) =
            CommitmentEntity(id = text, text = text, status = status, dueAt = null, createdAt = createdAt, updatedAt = createdAt)
        val context = DayContext.build(
            today, zone,
            commitments = listOf(
                undated("Ask Ilqar about the dataset", createdAt = 300),
                undated("Read the lease", createdAt = 100),
                undated("Fix the bike", createdAt = 200),
                undated("Book the dentist", createdAt = 400),
                undated("Back up the laptop", createdAt = 500),
                undated("Call the bank", createdAt = 600),
                undated("Old closed one", createdAt = 50, status = CommitmentStatus.DONE),
                loop("Dated one", today.plusDays(3)),
            ),
            journal = emptyList(), yesterday = null, runs = emptyList(), jobNames = emptyMap(), nowMs = now,
        )
        assertEquals(
            listOf("Read the lease", "Fix the bike", "Ask Ilqar about the dataset", "Book the dentist", "Back up the laptop"),
            context.undated,
        )
        assertTrue(!context.isEmpty)
        assertTrue(context.render(), context.render().contains("- Still open, no date: Read the lease; Fix the bike"))
    }
}
