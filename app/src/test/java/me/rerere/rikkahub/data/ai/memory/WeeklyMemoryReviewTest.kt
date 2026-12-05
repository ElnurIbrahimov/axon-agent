package me.rerere.rikkahub.data.ai.memory

import me.rerere.rikkahub.data.model.AssistantMemory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The weekly memory check picks what most needs a look and skips what was just checked. */
class WeeklyMemoryReviewTest {

    private val day = 24L * 60 * 60 * 1000
    private val now = 1_000L * day

    private fun memory(
        id: Int,
        ageDays: Long = 30,
        used: Int = 0,
        pinned: Boolean = false,
        reviewedDaysAgo: Long? = null,
        tags: String? = null,
    ) = AssistantMemory(
        id = id,
        content = "fact $id",
        createdAt = now - ageDays * day,
        updatedAt = now - ageDays * day,
        usedCount = used,
        pinned = pinned,
        reviewedAt = reviewedDaysAgo?.let { now - it * day },
        tags = tags,
    )

    @Test
    fun `conflicts first, then new, then stale, then most used`() {
        val picks = weeklyReviewPicks(
            listOf(
                memory(1, ageDays = 30, used = 3),
                memory(2, ageDays = 2),
                memory(3, ageDays = 400),
                memory(4, ageDays = 30, used = 9),
                memory(5, ageDays = 30, used = 1),
            ),
            conflictIds = setOf(5),
            nowMs = now,
        )
        assertEquals(listOf(5, 2, 3, 4, 1), picks.map { it.memory.id })
        assertEquals(ReviewReason.CONFLICT, picks.first().reason)
        assertEquals(ReviewReason.USED, picks.last().reason)
    }

    @Test
    fun `a suggested duplicate comes after conflicts and names the memory it would merge into`() {
        val older = memory(1, ageDays = 30)
        val newer = memory(2, ageDays = 3)
        val picks = weeklyReviewPicks(
            listOf(older, newer, memory(3, ageDays = 30), memory(4, ageDays = 30, used = 2)),
            conflictIds = setOf(3),
            nowMs = now,
            duplicates = listOf(me.rerere.rikkahub.data.repository.DuplicateSuggestion(remove = older, keep = newer)),
        )
        assertEquals(listOf(3, 1), picks.take(2).map { it.memory.id })
        val duplicate = picks[1]
        assertEquals(ReviewReason.DUPLICATE, duplicate.reason)
        assertEquals(2, duplicate.other?.id)
        // The memory it would merge into is not also offered as its own card.
        assertTrue(picks.none { it.memory.id == 2 && it.reason == ReviewReason.DUPLICATE })
    }

    @Test
    fun `pinned, archived and recently checked rows are left out, and the list is capped`() {
        val picks = weeklyReviewPicks(
            listOf(
                memory(1, ageDays = 1, pinned = true),
                memory(2, ageDays = 1, tags = "archived"),
                memory(3, ageDays = 1, reviewedDaysAgo = 10),
                memory(4, ageDays = 1, reviewedDaysAgo = 200),
            ),
            conflictIds = emptySet(),
            nowMs = now,
        )
        assertEquals(listOf(4), picks.map { it.memory.id })
        val many = (1..20).map { memory(it, ageDays = 1) }
        assertTrue(weeklyReviewPicks(many, emptySet(), now).size == WeeklyMemoryReview.MAX_CARDS)
    }
}
