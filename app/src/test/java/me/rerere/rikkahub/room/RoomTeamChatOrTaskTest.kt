package me.rerere.rikkahub.room

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * L5: during a team task an owner message to nobody in particular was always taken as task input
 * ("lol nice" carried the task on). Now the room asks "Part of the task, or just chat?" unless
 * the team had asked him something.
 */
class RoomTeamChatOrTaskTest {

    private val lead = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001")
    private val running = RoomTaskFlow.start("plan the weekend", lead, "t1", 0).copy(phase = TeamPhase.RUNNING)

    @Test
    fun `a message while the task is paused or going may be chat`() {
        assertTrue(RoomTaskFlow.holdsAsChatOrTask(RoomTaskFlow.pausedByOwner(running)))
        assertTrue(RoomTaskFlow.holdsAsChatOrTask(running))
    }

    @Test
    fun `carry on is task input, not a question`() {
        val paused = RoomTaskFlow.pausedByOwner(running)
        listOf("Carry on", "carry on.", "继续", "davam et", "Продолжай!").forEach {
            assertFalse(it, RoomTaskFlow.holdsAsChatOrTask(paused, it))
        }
        assertTrue(RoomTaskFlow.holdsAsChatOrTask(paused, "lol nice"))
    }

    @Test
    fun `a message after the team asked him something is the answer`() {
        val asked = running.copy(phase = TeamPhase.ASK_OWNER, resumeTo = TeamPhase.CHECK, question = "Which dates?")
        assertFalse(RoomTaskFlow.holdsAsChatOrTask(asked))
    }

    @Test
    fun `no task, or a finished one, holds nothing`() {
        assertFalse(RoomTaskFlow.holdsAsChatOrTask(null))
        assertFalse(RoomTaskFlow.holdsAsChatOrTask(running.copy(phase = TeamPhase.DONE)))
        assertFalse(RoomTaskFlow.holdsAsChatOrTask(running.copy(phase = TeamPhase.CANCELLED)))
    }

    @Test
    fun `the question survives a reload`() {
        val config = RoomConfig(teamTask = RoomTaskFlow.pausedByOwner(running).copy(chatOrTask = "m1"))
        assertEquals("m1", RoomConfig.decode(RoomConfig.encode(config)).teamTask?.chatOrTask)
        assertEquals(null, RoomConfig.decode(RoomConfig.encode(RoomConfig(teamTask = running))).teamTask?.chatOrTask)
    }
}
