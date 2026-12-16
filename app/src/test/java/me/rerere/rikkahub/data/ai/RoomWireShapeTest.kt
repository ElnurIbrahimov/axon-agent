package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * audit/rooms P3 - the request shape of a room turn.
 *
 * Two invariants are pinned here because both are invisible until a second agent answers:
 *
 *  - a room request ENDS with a user turn, or the provider continues the previous speaker's
 *    assistant message instead of starting a new one;
 *  - a 1:1 request is byte-identical, or prompt caching degrades for every ordinary chat.
 */
class RoomWireShapeTest {

    private val host = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001")
    private val coder = Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002")

    private fun msg(role: MessageRole, text: String, speaker: Uuid? = null) = UIMessage(
        role = role,
        parts = listOf(UIMessagePart.Text(text)),
        speakerId = speaker,
    )

    private val history = listOf(
        msg(MessageRole.USER, "plan the release"),
        msg(MessageRole.ASSISTANT, "I'll take planning", speaker = host),
    )

    @Test
    fun `a room turn appends exactly one synthetic user turn`() {
        val wire = buildWireMessages(history, "volatile", roomTurnCue = "The floor is yours.")

        assertEquals(history.size + 1, wire.size)
        val tail = wire.last()
        assertEquals(MessageRole.USER, tail.role)
        assertTrue("the cue must be wire-only", tail.isSynthetic)
        val text = (tail.parts.single() as UIMessagePart.Text).text
        assertTrue(text.contains("The floor is yours."))
        // The stored history is not mutated.
        assertEquals(2, history.size)
    }

    @Test
    fun `a one-to-one turn gains nothing`() {
        val wire = buildWireMessages(history, "volatile")
        assertEquals(history.size, wire.size)
        assertFalse(wire.any { it.isSynthetic })
        assertEquals(MessageRole.ASSISTANT, wire.last().role)
        assertEquals("I'll take planning", wire.last().toText())
    }

    @Test
    fun `the volatile block still rides the last user turn, not the synthetic one`() {
        val wire = buildWireMessages(history, "Today is Monday.", roomTurnCue = "Your turn.")
        val realUser = wire.first { it.role == MessageRole.USER && !it.isSynthetic }
        val text = realUser.parts.filterIsInstance<UIMessagePart.Text>().joinToString(" ") { it.text }
        assertTrue("volatile context belongs on the real user turn", text.contains("Today is Monday."))
        assertTrue(realUser.parts.first() is UIMessagePart.Text)
        assertTrue(
            (realUser.parts.first() as UIMessagePart.Text).text.startsWith("<context>"),
        )
    }

    @Test
    fun `a blank cue leaves the request with no room turn`() {
        val wire = buildWireMessages(history, "volatile", roomTurnCue = "")
        assertEquals(history.size, wire.size)
        assertEquals(MessageRole.ASSISTANT, wire.last().role)
    }

    @Test
    fun `a room context without a cue carries no trailing turn`() {
        val context = RoomPromptContext(preamble = "## Group conversation")
        val wire = buildWireMessages(history, "volatile", context.cue)
        assertEquals(MessageRole.ASSISTANT, wire.last().role)
    }

    @Test
    fun `the per-speaker projection is a wire view and never touches the emitted history`() {
        val pass = me.rerere.rikkahub.room.RoomPass.marker(coder)
        val stored = listOf(
            msg(MessageRole.USER, "plan the release"),
            msg(MessageRole.ASSISTANT, "I'll take planning", speaker = host),
            pass,
            msg(MessageRole.ASSISTANT, "I'll cut the build", speaker = coder),
        )
        val spec = RoomProjectionSpec(
            selfId = coder,
            hostId = host,
            names = mapOf(host to "Host", coder to "Coder"),
        )

        val wire = buildWireMessages(stored, "", roomTurnCue = "Your turn.", projection = spec)

        // The request sees the host as a <msg from> user turn and the silent turn gone...
        assertFalse(
            "the pass marker must not reach a provider",
            wire.any { me.rerere.rikkahub.room.RoomPass.isMarker(it) },
        )
        assertTrue(
            "a peer's turn must be named for the model",
            wire.any { it.role == MessageRole.USER && it.toText().contains("<msg from=\"Host\">") },
        )
        // ...while the list the loop emits from (and the service persists) is untouched.
        assertEquals(4, stored.size)
        assertTrue(me.rerere.rikkahub.room.RoomPass.isMarker(stored[2]))
        assertEquals("I'll take planning", stored[1].toText())
        assertFalse(
            "the stored history must never carry a wire label",
            stored.any { it.toText().contains("<msg from=") },
        )
    }

    @Test
    fun `a room request never has two user turns in a row and ends on a user turn`() {
        val stored = listOf(
            msg(MessageRole.USER, "plan the release"),
            msg(MessageRole.ASSISTANT, "I'll take planning", speaker = host),
            msg(MessageRole.ASSISTANT, "and I the build", speaker = coder),
            msg(MessageRole.USER, "great, go"),
        )
        val spec = RoomProjectionSpec(
            selfId = coder,
            hostId = host,
            names = mapOf(host to "Host", coder to "Coder"),
            ownerName = "Sam",
        )
        val wire = buildWireMessages(stored, "Today is Monday.", roomTurnCue = "Your turn.", projection = spec)

        assertEquals(MessageRole.USER, wire.last().role)
        wire.zipWithNext().forEach { (a, b) ->
            assertFalse("two user turns in a row", a.role == MessageRole.USER && b.role == MessageRole.USER)
        }
        // The volatile block rides the owner's newest message, ahead of its <msg> wrapper.
        val last = wire.last().parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }
        assertTrue(last.indexOf("Today is Monday.") < last.indexOf("<msg from=\"Sam\">\ngreat, go"))
        assertTrue(last.endsWith("<context>\nYour turn.\n</context>"))
        // Merging twice changes nothing.
        assertEquals(wire, wire.mergeUserRuns())
    }

    @Test
    fun `a room request with no owner message carries the block inside the cue`() {
        val stored = listOf(msg(MessageRole.ASSISTANT, "board says go", speaker = host))
        val spec = RoomProjectionSpec(selfId = coder, hostId = host, names = mapOf(host to "Host", coder to "Coder"))
        val wire = buildWireMessages(stored, "Today is Monday.", roomTurnCue = "Your turn.", projection = spec)
        assertTrue(wire.none { it.role == MessageRole.SYSTEM })
        assertTrue(wire.last().toText().contains("Today is Monday.\n\nYour turn."))
    }

    @Test
    fun `a null projection is exactly the pre-rooms request`() {
        // The default parameter must stay a no-op: every 1:1 turn relies on it for prompt caching.
        assertEquals(
            buildWireMessages(history, "volatile"),
            buildWireMessages(history, "volatile", projection = null),
        )
    }

    @Test
    fun `B7 a 1-1 request with a crew note has one user turn per turn, in order, one without is untouched`() {
        val crew = me.rerere.rikkahub.data.ai.tools.CrewNotes
        val record = msg(MessageRole.USER, "Scout: open 9 to 5").copy(appOrigin = crew.CREW_RESULTS_ORIGIN, isSynthetic = true)
        val cue = msg(MessageRole.USER, "## Team task: plan (you lead)").copy(appOrigin = crew.CREW_CUE_ORIGIN, isSynthetic = true)
        val request = history + msg(MessageRole.USER, "Crew task: plan the release") + record + cue

        val wire = request.mergedForRoles(room = false)

        wire.zipWithNext().forEach { (a, b) ->
            assertFalse("two user turns in a row", a.role == MessageRole.USER && b.role == MessageRole.USER)
        }
        assertEquals(
            listOf("Crew task: plan the release", "Scout: open 9 to 5", "## Team task: plan (you lead)"),
            wire.last().parts.map { (it as UIMessagePart.Text).text },
        )
        assertFalse("his words in it: not the app's own", wire.last().isSynthetic)
        assertEquals("the list it came from keeps them apart, origins and all", 5, request.size)
        assertEquals(crew.CREW_CUE_ORIGIN, request.last().appOrigin)
        // An ordinary 1:1 request goes out as it is, for prompt caching.
        val plain = history + msg(MessageRole.USER, "a") + msg(MessageRole.USER, "b")
        assertSame(plain, plain.mergedForRoles(room = false))
    }
}
