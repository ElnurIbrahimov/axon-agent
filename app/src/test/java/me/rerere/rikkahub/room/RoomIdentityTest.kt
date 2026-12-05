package me.rerere.rikkahub.room

import kotlinx.datetime.LocalDateTime
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.ui.theme.AgentColors
import me.rerere.rikkahub.ui.theme.Kiln
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/** Who-said-what in a room: colours, leaked labels, header grouping and each member's request. */
class RoomIdentityTest {

    private val marianne = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001")
    private val rex = Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002")
    private val juno = Uuid.parse("cccccccc-0000-0000-0000-000000000003")
    private val names = mapOf(marianne to "Marianne", rex to "Rex", juno to "Juno")

    // ---- colours ----

    @Test
    fun `colours are stable, distinct and a picked accent wins`() {
        val roster = (1..6).map { Uuid.random() to null }
        val first = AgentColors.assign(roster)
        assertEquals(first, AgentColors.assign(roster))
        assertEquals(6, first.values.toSet().size)

        val picked = AgentColors.assign(listOf(marianne to "plum", rex to "plum"))
        assertEquals(Kiln.PLUM, picked[marianne])
        assertEquals(Kiln.PLUM, picked[rex])
        val mixed = AgentColors.assign(listOf(marianne to null, rex to Kiln.fromWire("sage")?.wire))
        assertEquals(Kiln.SAGE, mixed[rex])
        assertTrue(mixed[marianne] != Kiln.SAGE)
    }

    @Test
    fun `a collision moves the later member, rose is the last resort`() {
        val a = Uuid.random()
        val same = generateSequence { Uuid.random() }.first { AgentColors.autoKiln(it) == AgentColors.autoKiln(a) }
        val colours = AgentColors.assign(listOf(a to null, same to null))
        assertEquals(AgentColors.autoKiln(a), colours[a])
        assertTrue(colours[same] != colours[a])
    }

    // ---- leaked labels ----

    @Test
    fun `an agent's own leaked label is hidden, other text is not`() {
        assertEquals("Sure", RoomText.stripSpeakerPrefix("[Marianne]: Sure", "Marianne"))
        assertEquals("Sure", RoomText.stripSpeakerPrefix("**Marianne:** Sure", "Marianne"))
        assertEquals("Sure", RoomText.stripSpeakerPrefix("Marianne — Sure", "Marianne"))
        assertEquals("Sure", RoomText.stripSpeakerPrefix("[Marianne] Sure", "Marianne"))
        assertEquals("Sure", RoomText.stripSpeakerPrefix("Writer Bot: Sure", "Writer Bot"))
        assertEquals("Marianne's plan works.", RoomText.stripSpeakerPrefix("Marianne's plan works.", "Marianne"))
        assertEquals("Rex: no", RoomText.stripSpeakerPrefix("Rex: no", "Marianne"))
    }

    // ---- names ----

    @Test
    fun `a member with a blank name is shown under the default name, a named one under its own`() {
        assertEquals("Default assistant", RoomText.memberName("", "Default assistant"))
        assertEquals("Default assistant", RoomText.memberName(" ", "Default assistant"))
        assertEquals("Rex", RoomText.memberName("Rex", "Default assistant"))
    }

    @Test
    fun `at Default assistant routes to the nameless member`() {
        // T7: the To-line showed "@Default assistant" but the round matched mentions on the raw
        // (empty) name, so the message went to nobody in particular.
        val nameless = me.rerere.rikkahub.data.model.Assistant(name = "")
        val rex = me.rerere.rikkahub.data.model.Assistant(name = "Rex")
        val names = RoomText.memberNames(listOf(nameless, rex), "Default assistant")
        assertEquals(mapOf(nameless.id to "Default assistant", rex.id to "Rex"), names)
        val members = listOf(nameless.id, rex.id)
        assertEquals(listOf(nameless.id), RoomMention.parse("@Default assistant what do you think?", members, names))
        assertEquals(listOf(rex.id, nameless.id), RoomMention.parse("@Rex and @Default assistant, both of you", members, names))
    }

    @Test
    fun `in a Russian UI both the Russian and the English default name route`() {
        // Fix round 1, m8: the room shows the localized name, and the English one he may still type.
        val russian = "Ассистент по умолчанию"
        val nameless = me.rerere.rikkahub.data.model.Assistant(name = "")
        val rex = me.rerere.rikkahub.data.model.Assistant(name = "Rex")
        try {
            val names = RoomText.memberNames(listOf(nameless, rex), RoomText.useDefaultMemberName(russian))
            assertEquals(russian, names[nameless.id])
            val members = listOf(nameless.id, rex.id)
            assertEquals(listOf(nameless.id), RoomMention.parse("@Default assistant what do you think?", members, names))
            assertEquals(listOf(nameless.id), RoomMention.parse("@Ассистент по умолчанию, что думаешь?", members, names))
            assertEquals("a named member is untouched", listOf(rex.id), RoomMention.parse("@Rex?", members, names))
        } finally {
            RoomText.useDefaultMemberName("Default assistant")
        }
    }

    // ---- grouping ----

    private fun at(speaker: Uuid?, minute: Int, second: Int = 0) = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(UIMessagePart.Text("x")),
        speakerId = speaker,
        createdAt = LocalDateTime(2026, 11, 15, 10, minute, second),
    )

    @Test
    fun `same agent within three minutes shares a header`() {
        assertTrue(RoomText.continues(at(rex, 0), at(rex, 2, 59)))
        assertFalse(RoomText.continues(at(rex, 0), at(rex, 3, 1)))
        assertFalse(RoomText.continues(at(rex, 0), at(juno, 1)))
        assertFalse(RoomText.continues(UIMessage.user("hi"), at(rex, 1)))
        assertFalse(RoomText.continues(RoomPass.marker(rex), at(rex, 0)))
        assertFalse(RoomText.continues(null, at(rex, 0)))
    }

    // ---- each member's request ----

    private fun inputs(speaker: Uuid?, wake: RoomWake? = RoomWake(rex, false, WakeReason.MENTIONED)) = RoomTurnInputs(
        conversationId = Uuid.parse("eeeeeeee-0000-0000-0000-000000000005"),
        speaker = speaker,
        wake = wake,
        hostId = marianne,
        members = listOf(marianne, rex, juno),
        mode = RoomMode.MENTION,
        names = names,
        roles = mapOf(rex to "research"),
        ownerName = "Sam",
        board = "",
        sealed = setOf(marianne),
    )

    @Test
    fun `a one-to-one turn gets no room context`() {
        assertNull(buildRoomPromptContext(inputs(speaker = null)))
        assertNull(buildRoomPromptContext(inputs(speaker = rex).copy(members = listOf(rex))))
    }

    @Test
    fun `a member's request carries its view, its cache key and its guard rails`() {
        val context = buildRoomPromptContext(inputs(speaker = rex))
        assertNotNull(context)
        context!!
        assertTrue(context.preamble.contains("You are Rex,"))
        assertTrue(context.preamble.contains("- Rex (you): research"))
        assertTrue(context.cue!!.contains("Sam asked you by name"))
        assertEquals(rex, context.projection!!.selfId)
        assertEquals("Sam", context.projection!!.ownerName)
        assertEquals("eeeeeeee-0000-0000-0000-000000000005/$rex", context.cacheSessionId)
        assertEquals(rex, context.replyOwner!!.speakerId)
        assertFalse("only the host owns untagged turns", context.replyOwner!!.untaggedIsMine)
        assertEquals(setOf(marianne), context.replyOwner!!.sealed)
        assertEquals("Rex", context.speakerCut!!.self)
        assertEquals(listOf("Marianne", "Juno"), context.speakerCut!!.others)
    }

    @Test
    fun `a resume after an approval has no new cue`() {
        val context = buildRoomPromptContext(inputs(speaker = rex, wake = null))!!
        assertNull(context.cue)
    }
}
