package me.rerere.rikkahub.ui.pages.chat.room

import me.rerere.rikkahub.data.db.entity.RoomTaskEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * audit/2026-10-29 room-3 - the strip's numbers.
 *
 * Derived from the board rather than stored beside it, so the only thing worth pinning is what each
 * status counts as. A finished task is not "open" (a strip that never falls back to zero is the
 * usual bug in counters like this), and an empty board must say nothing at all.
 */
class RoomBoardCountsTest {

    private fun task(id: String, status: RoomTaskEntity.Status) = RoomTaskEntity(
        id = id,
        conversationId = "c",
        title = "t$id",
        status = status.wire,
        attempts = 0,
        createdAtMs = 0,
        updatedAtMs = 0,
    )

    @Test
    fun `an empty board renders nothing in the strip`() {
        assertTrue(RoomBoardCounts.of(emptyList()).isEmpty)
        assertTrue(RoomBoardCounts.EMPTY.isEmpty)
    }

    @Test
    fun `each live status counts once`() {
        val counts = RoomBoardCounts.of(
            listOf(
                task("1", RoomTaskEntity.Status.OPEN),
                task("2", RoomTaskEntity.Status.OPEN),
                task("3", RoomTaskEntity.Status.CLAIMED),
                task("4", RoomTaskEntity.Status.BLOCKED),
            ),
        )
        assertEquals(2, counts.open)
        assertEquals(1, counts.working)
        assertEquals(1, counts.blocked)
        assertFalse(counts.isEmpty)
    }

    @Test
    fun `finished work is not counted as open`() {
        val counts = RoomBoardCounts.of(
            listOf(
                task("1", RoomTaskEntity.Status.DONE),
                task("2", RoomTaskEntity.Status.DROPPED),
            ),
        )
        assertTrue("a done or dropped task is not live work", counts.isEmpty)
    }
}
