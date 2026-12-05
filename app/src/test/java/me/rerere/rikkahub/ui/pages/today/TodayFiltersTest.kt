package me.rerere.rikkahub.ui.pages.today

import me.rerere.rikkahub.data.commitments.CommitmentStatus
import me.rerere.rikkahub.data.db.entity.CommitmentEntity
import me.rerere.rikkahub.data.timeline.TimelineEvent
import me.rerere.rikkahub.data.timeline.TimelineKind
import me.rerere.rikkahub.data.timeline.TimelineTarget
import org.junit.Assert.assertEquals
import org.junit.Test

/** The Today page shows what is due by tonight and only today's events. */
class TodayFiltersTest {

    private fun commitment(id: String, dueAt: Long?, status: String = CommitmentStatus.OPEN) =
        CommitmentEntity(id = id, text = id, status = status, dueAt = dueAt, createdAt = 0L, updatedAt = 0L)

    private fun event(id: String, at: Long) =
        TimelineEvent(id = id, kind = TimelineKind.CHAT, title = id, snippet = "", timestampMs = at, target = TimelineTarget.Memory)

    @Test
    fun `open commitments due by tonight, overdue first`() {
        val endOfDay = 1_000L
        val rows = dueToday(
            listOf(
                commitment("tonight", 900L),
                commitment("overdue", 100L),
                commitment("tomorrow", 1_500L),
                commitment("no date", null),
                commitment("done", 200L, CommitmentStatus.DONE),
                commitment("snoozed", 300L, CommitmentStatus.SNOOZED),
            ),
            endOfDay,
        )
        assertEquals(listOf("overdue", "tonight"), rows.map { it.id })
    }

    @Test
    fun `only today's events, newest first, capped`() {
        val start = 10_000L
        val events = listOf(event("yesterday", 9_000L), event("morning", 11_000L), event("noon", 12_000L), event("evening", 13_000L))
        assertEquals(listOf("evening", "noon", "morning"), todayEvents(events, start).map { it.id })
        assertEquals(listOf("evening", "noon"), todayEvents(events, start, max = 2).map { it.id })
    }

    @Test
    fun `the still open card holds the oldest undated open loops, five at most`() {
        // T3: undated loops waited on the Commitments page until he opened it.
        fun undated(id: String, createdAt: Long, status: String = CommitmentStatus.OPEN) =
            CommitmentEntity(id = id, text = id, status = status, dueAt = null, createdAt = createdAt, updatedAt = createdAt)
        val rows = stillOpen(
            listOf(
                undated("c", 30L), undated("a", 10L), undated("f", 60L), undated("b", 20L),
                undated("e", 50L), undated("d", 40L),
                undated("done", 1L, CommitmentStatus.DONE),
                undated("snoozed", 2L, CommitmentStatus.SNOOZED),
                commitment("dated", 900L),
            ),
        )
        assertEquals(listOf("a", "b", "c", "d", "e"), rows.map { it.id })
        assertEquals("no undated loop, no card", emptyList<CommitmentEntity>(), stillOpen(listOf(commitment("dated", 900L))))
    }
}
