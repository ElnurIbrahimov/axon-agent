package me.rerere.rikkahub.room

import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.model.Assistant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A member's voice card: drafted once from its own instructions, one short line, never junk. */
class RoomVoiceCardTest {

    @Test
    fun `the draft prompt carries the agent's own instructions, its role and the limit`() {
        val prompt = RoomVoiceCard.prompt(
            name = "Rex",
            systemPrompt = "You are Rex. You track money and you are blunt.",
            role = "budget",
        )
        assertTrue(prompt.contains("Agent: Rex"))
        assertTrue(prompt.contains("Role: budget"))
        assertTrue(prompt.contains("You track money and you are blunt."))
        assertTrue(prompt.contains("at most ${RoomVoiceCard.MAX_CHARS} characters"))
        assertTrue(prompt.endsWith("Answer with the line only."))
    }

    @Test
    fun `an agent with no instructions still gets a prompt`() {
        assertTrue(RoomVoiceCard.prompt("", "  ").contains("(none: a general assistant)"))
    }

    @Test
    fun `the answer is read as one clean line`() {
        assertEquals("blunt numbers guy, sceptical, short", RoomVoiceCard.parse("blunt numbers guy, sceptical, short"))
        assertEquals("blunt numbers guy, sceptical, short", RoomVoiceCard.parse("\"Blunt numbers guy, sceptical, short.\"").let { it?.lowercase() })
        assertEquals("warm planner, concrete", RoomVoiceCard.parse("Voice card: warm planner, concrete"))
        assertEquals("warm planner, concrete", RoomVoiceCard.parse("Juno: warm planner, concrete", name = "Juno"))
        assertEquals("dry, exact", RoomVoiceCard.parse("```\n- dry, exact\n```"))
    }

    @Test
    fun `an unusable answer gives no card`() {
        assertNull(RoomVoiceCard.parse(""))
        assertNull(RoomVoiceCard.parse("   \n "))
        assertNull(RoomVoiceCard.parse("ok"))
        assertNull(RoomVoiceCard.parse("I can't write that without more context."))
        assertNull(RoomVoiceCard.parse("Sorry, I need the agent's instructions."))
    }

    @Test
    fun `a long answer is cut to the limit at a comma or a space`() {
        val long = "patient teacher, explains with small examples, checks understanding, never rushes, gentle humour"
        val card = RoomVoiceCard.parse(long)!!
        assertTrue(card, card.length <= RoomVoiceCard.MAX_CHARS)
        assertEquals("whole descriptors only", "patient teacher, explains with small examples, checks understanding", card)
        assertEquals("one line", RoomVoiceCard.clean("one\n  line"))
    }

    @Test
    fun `draft asks once with the agent's prompt and returns the parsed card`() = runBlocking {
        val asked = mutableListOf<String>()
        val rex = Assistant(name = "Rex", systemPrompt = "You are Rex, a blunt numbers guy.", roomRole = "budget")
        val card = draftRoomPersona(rex) { prompt ->
            asked += prompt
            "Voice card: blunt numbers guy, sceptical, short."
        }?.voice
        assertEquals("blunt numbers guy, sceptical, short", card)
        assertEquals(1, asked.size)
        assertTrue(asked.single().contains("You are Rex, a blunt numbers guy."))
    }

    @Test
    fun `no answer, no card`() = runBlocking {
        val rex = Assistant(name = "Rex")
        assertNull(draftRoomPersona(rex) { null })
        assertNull(draftRoomPersona(rex) { "Sorry, I cannot help with that." }?.voice)
    }
}
