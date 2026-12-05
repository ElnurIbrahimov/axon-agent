package me.rerere.rikkahub.room

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/** The room's pick: who answers an unaddressed message, and how its answer is read. */
class RoomSelectorTest {

    private val marianne = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001")
    private val rex = Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002")
    private val juno = Uuid.parse("cccccccc-0000-0000-0000-000000000003")
    private val byName = mapOf("Marianne" to marianne, "Rex" to rex, "Juno" to juno)

    private fun wave(vararg members: Uuid) = members.map { RoomWake(it, isLast = false, reason = WakeReason.WAVE) }

    @Test
    fun `only a wave of three or more is worth a pick`() {
        assertTrue(RoomSelector.worthPicking(wave(marianne, rex, juno)))
        assertFalse("two members: the pick would cost more than it saves", RoomSelector.worthPicking(wave(marianne, rex)))
        val named = listOf(RoomWake(rex, isLast = false, reason = WakeReason.MENTIONED)) + wave(marianne, juno)
        assertFalse("anyone named is not left to the pick", RoomSelector.worthPicking(named))
    }

    @Test
    fun `the answer names members, in any case, with or without @, inside a fence`() {
        assertEquals(setOf(rex), RoomSelector.parse("""{"answer": ["Rex"]}""", byName))
        assertEquals(setOf(rex, juno), RoomSelector.parse("```json\n{\"answer\": [\"@rex\", \" Juno \"]}\n```", byName))
        assertEquals("a pick of nobody is a valid pick", emptySet<Uuid>(), RoomSelector.parse("""{"answer": []}""", byName))
    }

    @Test
    fun `an unreadable answer, or one naming nobody here, lets everyone answer`() {
        assertNull(RoomSelector.parse("Rex and Juno should answer.", byName))
        assertNull(RoomSelector.parse("""{"answer": ["Bob"]}""", byName))
        assertNull(RoomSelector.parse("""{"pick": ["Rex"]}""", byName))
        assertNull(RoomSelector.parse("""{"answer": [""", byName))
    }

    @Test
    fun `the prompt carries roles, quiet members, recent lines and the message`() {
        val prompt = RoomSelector.prompt(
            ownerName = "Sam",
            message = "Which hotel near the old town?",
            recent = listOf("Sam" to "We land in Lisbon on Friday", "Rex" to "Flights are booked"),
            candidates = listOf(
                RoomSelector.Candidate("Marianne", "plans and decides", RoomVoice.NORMAL),
                RoomSelector.Candidate("Rex", "travel and bookings", RoomVoice.NORMAL),
                RoomSelector.Candidate("Juno", "", RoomVoice.QUIET),
            ),
        )
        assertTrue(prompt.contains("- Rex: travel and bookings"))
        assertTrue(prompt.contains("- Juno (quiet)"))
        assertTrue(prompt.contains("Rex: Flights are booked"))
        assertTrue(prompt.contains("New message from Sam:\nWhich hotel near the old town?"))
        assertTrue(prompt.contains("{\"answer\": [\"Name\", ...]}"))
        assertFalse("nobody remembers anything: no such line", prompt.contains("remembers"))
    }

    @Test
    fun `a member with its own memories of this is marked and preferred in the prompt`() {
        val prompt = RoomSelector.prompt(
            ownerName = "Sam",
            message = "How much can I spend in Gabala?",
            recent = emptyList(),
            candidates = listOf(
                RoomSelector.Candidate("Marianne", "plans and decides", RoomVoice.NORMAL),
                RoomSelector.Candidate("Rex", "", RoomVoice.QUIET, privateHits = 2),
            ),
        )
        assertTrue(prompt, prompt.contains("- Rex (quiet) (remembers)"))
        assertTrue(prompt, prompt.contains("has its own memories of Sam that fit this message and the others lack: prefer it."))
        assertFalse(prompt, prompt.contains("- Marianne: plans and decides (remembers)"))
    }

    @Test
    fun `the member who knows most from its own memory joins a pick that left it out`() {
        assertEquals(setOf(marianne, juno), RoomSelector.preferPrivate(setOf(marianne), mapOf(rex to 1, juno to 3)))
        assertEquals("already picked", setOf(juno), RoomSelector.preferPrivate(setOf(juno), mapOf(juno to 2)))
        assertEquals("nobody knows anything", setOf(marianne), RoomSelector.preferPrivate(setOf(marianne), mapOf(rex to 0)))
        assertNull("no pick stays no pick", RoomSelector.preferPrivate(null, mapOf(rex to 4)))
    }

    @Test
    fun `members rank by what only they remember, ties keep their order`() {
        assertEquals(listOf(juno, marianne, rex), RoomSelector.rankByPrivate(listOf(marianne, rex, juno), mapOf(juno to 2)))
        assertEquals(listOf(marianne, rex), RoomSelector.rankByPrivate(listOf(marianne, rex), emptyMap()))
    }
}
