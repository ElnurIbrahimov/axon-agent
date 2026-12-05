package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.db.entity.CommitmentEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** D-8 program Phase 8 - nudge selection truth table. */
class CommitmentNudgeSelectionTest {

    private val now = 1_000_000_000_000L
    private val hour = 60L * 60 * 1000

    private fun row(
        id: String,
        status: String = "open",
        dueAt: Long? = now + hour,
        nudgedAt: Long? = null,
    ) = CommitmentEntity(
        id = id,
        text = "text $id",
        status = status,
        dueAt = dueAt,
        sourceConversationId = null,
        createdAt = now - 10_000,
        updatedAt = now - 10_000,
        nudgedAt = nudgedAt,
    )

    @Test
    fun `due within the window counts, far future does not`() {
        val rows = listOf(
            row("soon", dueAt = now + 30 * 60 * 1000),
            row("edge", dueAt = now + hour),          // exactly the window edge - included
            row("far", dueAt = now + 3 * hour),
            row("overdue", dueAt = now - 2 * hour),   // overdue still nudges
        )
        val picked = nudgeCandidates(rows, now).map { it.id }
        assertEquals(listOf("overdue", "soon", "edge"), picked)
    }

    @Test
    fun `quiet window suppresses recent nudges and expired ones return`() {
        val rows = listOf(
            row("recent", nudgedAt = now - hour),
            row("yesterday", nudgedAt = now - 25 * hour),
            row("never", nudgedAt = null),
        )
        val picked = nudgeCandidates(rows, now).map { it.id }
        // Same dueAt -> stable order keeps the input order of the survivors.
        assertEquals(listOf("yesterday", "never"), picked)
    }

    @Test
    fun `non-open and dateless rows never nudge`() {
        val rows = listOf(
            row("done", status = "done"),
            row("dropped", status = "dropped"),
            row("snoozed-open", status = "open", dueAt = null),
        )
        assertTrue(nudgeCandidates(rows, now).isEmpty())
    }

    @Test
    fun `same-commitment normalization and near-duplicate matching`() {
        // dig 09 F3
        assertTrue(me.rerere.rikkahub.data.commitments.sameCommitment("Call Mom on Friday", "call mom friday"))
        assertTrue(
            me.rerere.rikkahub.data.commitments.sameCommitment(
                "I'll send the report to Sarah",
                "send the report to Sarah",
            ),
        )
        org.junit.Assert.assertFalse(
            me.rerere.rikkahub.data.commitments.sameCommitment(
                "Call Mom on Friday",
                "Book the dentist on Friday",
            ),
        )
        org.junit.Assert.assertEquals(
            "",
            me.rerere.rikkahub.data.commitments.normalizeCommitmentText("  ,,, "),
        )
        org.junit.Assert.assertFalse(
            me.rerere.rikkahub.data.commitments.sameCommitment("", "anything"),
        )
    }

    @Test
    fun `mirror rows collapse into one notification group`() {
        // dig 09 F3 - same promise twice (a legacy duplicate) -> one group; the worker then
        // stamps the whole group so the sibling cannot re-nag next pass.
        val rows = listOf(
            row("a", dueAt = now + 30 * 60 * 1000).copy(text = "Call Mom on Friday"),
            row("b", dueAt = now + 45 * 60 * 1000).copy(text = "call mom friday"),
            row("c", dueAt = now + hour).copy(text = "Book the dentist"),
        )
        val groups = groupNudgeCandidates(nudgeCandidates(rows, now))
        assertEquals(2, groups.size)
        assertEquals(listOf("a", "b"), groups.first().map { it.id })
        assertEquals(listOf("c"), groups.last().map { it.id })
    }

    @Test
    fun `nudge worker respects the day-part window and hourly cadence`() {
        // dig 10 F-9
        org.junit.Assert.assertTrue(CommitmentNudgeWorker.NUDGE_WINDOW_START_HOUR == 8)
        org.junit.Assert.assertTrue(CommitmentNudgeWorker.NUDGE_WINDOW_END_HOUR == 22)
        var dir: java.io.File? = java.io.File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null && !java.io.File(dir, "settings.gradle.kts").exists()) dir = dir.parentFile
        val worker = java.io.File(
            dir, "app/src/main/java/me/rerere/rikkahub/service/CommitmentNudgeWorker.kt",
        ).readText().replace("\r\n", "\n")
        assertTrue(worker.contains("hourOfDay < NUDGE_WINDOW_START_HOUR || hourOfDay >= NUDGE_WINDOW_END_HOUR"))
        assertTrue(worker.contains("PeriodicWorkRequestBuilder<CommitmentNudgeWorker>(1, TimeUnit.HOURS)"))
    }
}
