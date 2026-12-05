package me.rerere.rikkahub.room

import me.rerere.rikkahub.data.db.entity.RoomTaskEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * audit/2026-10-29 room-3.3 - what the board costs in the prompt.
 *
 * The renderer is the only part of the board that is paid for on every wake, so the caps and the
 * empty-board case are the contract: no heading for no work, no unbounded rows, no note longer than
 * the row can carry.
 */
class RoomTaskBoardTest {

    private fun task(
        id: String,
        title: String,
        status: RoomTaskEntity.Status = RoomTaskEntity.Status.OPEN,
        owner: String? = null,
        blockedOn: String? = null,
        result: String? = null,
    ) = RoomTaskEntity(
        id = id,
        conversationId = "c",
        title = title,
        ownerMember = owner,
        status = status.wire,
        blockedOn = blockedOn,
        result = result,
        attempts = 0,
        createdAtMs = 0,
        updatedAtMs = 0,
    )

    @Test
    fun `an empty board renders as nothing at all`() {
        assertEquals("", RoomTaskBoard.render(emptyList()))
        assertEquals("", RoomTaskBoard.render(listOf(task("1", "gone", RoomTaskEntity.Status.DROPPED))))
    }

    @Test
    fun `a claimed task names its owner`() {
        val text = RoomTaskBoard.render(
            listOf(task("1", "write the parser", RoomTaskEntity.Status.CLAIMED, owner = "a")),
            ownerNames = mapOf("a" to "Coder"),
        )
        assertTrue(text, text.contains("- [claimed] write the parser (Coder)"))
    }

    @Test
    fun `a blocked task says what it waits for`() {
        val text = RoomTaskBoard.render(
            listOf(
                task("1", "deploy", RoomTaskEntity.Status.BLOCKED, owner = "a", blockedOn = "needs a token"),
            ),
            ownerNames = mapOf("a" to "Coder"),
        )
        assertTrue(text, text.contains("(Coder: needs a token)"))
    }

    @Test
    fun `a done task carries its report`() {
        val text = RoomTaskBoard.render(
            listOf(task("1", "survey", RoomTaskEntity.Status.DONE, owner = "a", result = "three vendors")),
            ownerNames = mapOf("a" to "Coder"),
        )
        assertTrue(text, text.contains("- [done] survey (Coder: three vendors)"))
    }

    @Test
    fun `an unknown owner does not leak a raw id`() {
        val text = RoomTaskBoard.render(
            listOf(task("1", "orphaned", RoomTaskEntity.Status.CLAIMED, owner = "dead-assistant-uuid")),
            ownerNames = emptyMap(),
        )
        assertFalse("a raw uuid must never reach the prompt", text.contains("dead-assistant-uuid"))
        assertTrue(text.contains("- [claimed] orphaned"))
    }

    @Test
    fun `the board stops at the row cap and counts the rest`() {
        val tasks = (1..20).map { task("$it", "task $it") }
        val text = RoomTaskBoard.render(tasks)
        assertEquals(RoomTaskBoard.MAX_ROWS, text.lines().count { it.startsWith("- [") })
        assertTrue(text, text.contains("+8 more on the board"))
    }

    @Test
    fun `a long note is truncated to the row budget`() {
        val text = RoomTaskBoard.render(
            listOf(
                task(
                    "1",
                    "long",
                    RoomTaskEntity.Status.DONE,
                    owner = "a",
                    result = "y".repeat(400),
                ),
            ),
            ownerNames = mapOf("a" to "Coder"),
        )
        assertTrue("a row must not carry 400 characters of report", text.length < 200)
    }
}
