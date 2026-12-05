package me.rerere.rikkahub.room

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Where the room stands after a round (C4) and the role line closing each turn (C5). */
class RoomStandingTest {

    @Test
    fun `the standing is read from a fenced answer and shown as short lines`() {
        val standing = RoomStanding.parse(
            "```json\n{\"agreed\": \"Lisbon in May\", \"disputed\": \"Rex wants Alfama, Juno Baixa\", \"open\": \"Sam: budget per night\"}\n```",
            anchorId = "a1",
        )!!
        assertEquals("a1", standing.anchorId)
        assertEquals(
            "- Agreed: Lisbon in May\n- Disputed: Rex wants Alfama, Juno Baixa\n- Waiting on: Sam: budget per night",
            standing.renderForCue(),
        )
        assertEquals("- Agreed: x", RoomStanding(agreed = "x").renderForCue())
    }

    @Test
    fun `an unreadable or empty answer gives no standing`() {
        assertNull(RoomStanding.parse("They mostly agree.", "a1"))
        assertTrue(RoomStanding.parse("""{"agreed": "", "disputed": "", "open": ""}""", "a1")!!.isEmpty)
    }

    @Test
    fun `the prompt carries the question, each answer by name and where it stood before`() {
        val prompt = RoomStanding.prompt(
            ownerName = "Sam",
            question = "Which part of Lisbon?",
            answers = listOf("Rex" to "Alfama, it's walkable", "Juno" to "Baixa is cheaper"),
            previous = RoomStanding(agreed = "Lisbon in May"),
        )
        assertTrue(prompt.contains("Sam asked:\nWhich part of Lisbon?"))
        assertTrue(prompt.contains("Rex: Alfama, it's walkable"))
        assertTrue(prompt.contains("Where it stood before:\n- Agreed: Lisbon in May"))
    }

    @Test
    fun `a member's turn shows the standing and ends with its role`() {
        val cue = RoomPreamble.cue(
            RoomCue(
                reason = WakeReason.WAVE,
                ownerName = "Sam",
                leadName = "Marianne",
                standing = "- Disputed: Rex wants Alfama, Juno Baixa",
                selfName = "Rex",
                role = "travel and bookings",
            )
        )
        assertTrue(cue.contains("Where the room stands after the last round:\n- Disputed: Rex wants Alfama, Juno Baixa"))
        assertTrue(cue.endsWith("Answer as Rex, from your role: travel and bookings."))

        val plain = RoomPreamble.cue(RoomCue(reason = WakeReason.WAVE, ownerName = "Sam", leadName = "Marianne"))
        assertFalse(plain.contains("Where the room stands"))
        assertFalse(plain.contains("Answer as"))
    }
}
