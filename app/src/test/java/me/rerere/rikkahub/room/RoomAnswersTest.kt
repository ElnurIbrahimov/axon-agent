package me.rerere.rikkahub.room

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * "How the room answers": one choice in place of two switches that contradicted each other
 * ("everyone at once" and "lead first"). Rooms saved with the old switches read as the choice
 * they meant, and the engine still reads the same two settings.
 */
class RoomAnswersTest {

    @Test
    fun `old saved switches map to the choice they meant`() {
        assertEquals("both on (the default)", RoomAnswers.LEAD_FIRST, RoomConfig.decode("""{"parallel":true,"leadFirst":true}""").answers)
        assertEquals("lead first off", RoomAnswers.ALL_AT_ONCE, RoomConfig.decode("""{"leadFirst":false}""").answers)
        assertEquals("at once off wins over lead first", RoomAnswers.TAKE_TURNS, RoomConfig.decode("""{"parallel":false,"leadFirst":true}""").answers)
        assertEquals(RoomAnswers.TAKE_TURNS, RoomConfig.decode("""{"parallel":false,"leadFirst":false}""").answers)
    }

    @Test
    fun `a room saved before either switch existed answers lead first`() {
        assertEquals(RoomAnswers.LEAD_FIRST, RoomConfig.decode("""{"purpose":"Trip"}""").answers)
        assertEquals(RoomAnswers.LEAD_FIRST, RoomConfig.decode(null).answers)
    }

    @Test
    fun `each choice sets what the engine reads, and survives a save`() {
        RoomAnswers.entries.forEach { choice ->
            val saved = RoomConfig.decode(RoomConfig.encode(RoomConfig().withAnswers(choice)))
            assertEquals(choice, saved.answers)
        }
        val together = RoomConfig().withAnswers(RoomAnswers.ALL_AT_ONCE)
        assertTrue(together.parallel)
        assertFalse(together.leadFirst)
        assertFalse(RoomConfig().withAnswers(RoomAnswers.TAKE_TURNS).parallel)
        val back = RoomConfig().withAnswers(RoomAnswers.TAKE_TURNS).withAnswers(RoomAnswers.LEAD_FIRST)
        assertTrue(back.parallel && back.leadFirst)
    }

    @Test
    fun `choosing keeps the room's other settings`() {
        val room = RoomConfig(purpose = "Trip", smartPick = false, reactRound = true)
        val chosen = room.withAnswers(RoomAnswers.ALL_AT_ONCE)
        assertEquals(room.copy(leadFirst = false), chosen)
    }
}
