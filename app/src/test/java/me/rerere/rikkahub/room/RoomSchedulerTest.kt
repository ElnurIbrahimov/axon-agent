package me.rerere.rikkahub.room

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * The roster every room shares, whether a message gets a round, the pass marker
 * older rounds wrote, and the wake a regenerated turn reuses. Who answers in what order is
 * [RoomInTurnTest]'s.
 */
class RoomSchedulerTest {

    private val host = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001")
    private val coder = Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002")
    private val writer = Uuid.parse("cccccccc-0000-0000-0000-000000000003")
    private val names = mapOf(host to "Aura", coder to "Coder", writer to "Writer")

    @Test
    fun `the roster puts the host first and drops duplicates`() {
        assertEquals(
            listOf(host, coder, writer),
            RoomScheduler.members(host, listOf(coder, writer, coder, host)),
        )
    }

    @Test
    fun `a headless sender never gets a round`() {
        // cron / telegram / browser / sub-agent / workflow keep driving the host only:
        // one turn, never a fan-out to the whole roster.
        assertFalse(RoomScheduler.shouldRun(RoomMode.OPEN_FLOOR, isHeadless = true, memberCount = 4))
        assertTrue(RoomScheduler.shouldRun(RoomMode.OPEN_FLOOR, isHeadless = false, memberCount = 4))
        assertFalse(RoomScheduler.shouldRun(RoomMode.NONE, isHeadless = false, memberCount = 4))
        assertFalse(RoomScheduler.shouldRun(RoomMode.MENTION, isHeadless = false, memberCount = 1))
    }

    @Test
    fun `a pass marker is attributable, empty, and projected only as a short note`() {
        val marker = RoomPass.marker(writer)
        assertTrue(RoomPass.isMarker(marker))
        assertEquals(writer, marker.speakerId)
        assertTrue(marker.parts.isEmpty())
        assertEquals(RoomPass.STOP_REASON, marker.stopReason)

        val projected = RoomProjection.project(
            messages = listOf(
                UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("go"))),
                marker,
                reply("my turn", speaker = coder),
            ),
            selfId = coder,
            hostId = host,
            names = names,
        )
        // N2 (D5): the others know the writer was there and passed; the marker itself never goes out.
        assertEquals(3, projected.size)
        assertEquals("<msg from=\"User\">\ngo\n</msg>\n", projected[0].toText())
        assertEquals("(Writer passed)\n", projected[1].toText())
        assertTrue(projected.none { RoomPass.isDropped(it) })
        assertEquals("my turn", projected[2].toText())
    }

    private fun reply(text: String, speaker: Uuid? = null) = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = if (text.isEmpty()) emptyList() else listOf(UIMessagePart.Text(text)),
        speakerId = speaker,
    )

    @Test
    fun `a deleted assistant is pruned from the roster on the next round`() {
        val ghost = Uuid.parse("99999999-0000-0000-0000-000000000009")
        // A deleted assistant stays in participants forever: no name, no model, so it can never
        // be woken, yet the settings sheet kept listing it as a member of the room.
        assertEquals(
            listOf(writer),
            RoomScheduler.pruneMembers(
                host = host,
                participants = listOf(writer, ghost),
                names = mapOf(host to "Aura", writer to "Writer"),
            ),
        )
        // The host is not a participant even if it was saved as one.
        assertEquals(
            listOf(writer),
            RoomScheduler.pruneMembers(host, listOf(host, writer), mapOf(host to "Aura", writer to "Writer")),
        )
    }

    @Test
    fun `a regenerated turn reuses the cue its first run had`() {
        // audit/2026-10-29 3.5 - regenerating without the wake re-runs the member under
        // different instructions, so the second answer is not the first answer retried.
        assertEquals(
            WakeReason.HOST,
            RoomWake.forRegenerate(host, host, RoomMode.MENTION, previousSpeaker = writer).reason,
        )
        assertEquals(
            WakeReason.MENTIONED,
            RoomWake.forRegenerate(writer, host, RoomMode.MENTION, previousSpeaker = host).reason,
        )
        // A derived role that may stay quiet (a take-turns hand-off, the open floor) comes back as
        // a named turn: the regenerate path never reads a pass, so its cue could post a literal one.
        assertEquals(
            WakeReason.MENTIONED,
            RoomWake.forRegenerate(writer, host, RoomMode.HOST_INVITES, previousSpeaker = host).reason,
        )
        assertEquals(
            WakeReason.MENTIONED,
            RoomWake.forRegenerate(writer, host, RoomMode.OPEN_FLOOR, previousSpeaker = null).reason,
        )
        RoomMode.entries.filter { it.isRoom }.forEach { mode ->
            listOf(host, null).forEach { previous ->
                assertFalse("$mode after $previous", RoomWake.forRegenerate(writer, host, mode, previousSpeaker = previous).reason.offersPass)
            }
        }
        assertFalse(
            "a regenerate is not the round's last wake; brevity would change the answer",
            RoomWake.forRegenerate(writer, host, RoomMode.MENTION, previousSpeaker = host).isLast,
        )
    }

    @Test
    fun `a regenerated turn keeps the reason its message recorded`() {
        // B1: regenerating a member he named (or replied to) in a host-invites or open-floor room
        // used to come back as a capped, folded hand-off.
        val named = RoomWake.forRegenerate(writer, host, RoomMode.HOST_INVITES, previousSpeaker = host, recorded = "named")
        assertEquals(WakeReason.MENTIONED, named.reason)
        assertEquals(RoomReplyLength.FULL, RoomReplyLength.of(named.reason))
        assertEquals(
            WakeReason.REPLY,
            RoomWake.forRegenerate(writer, host, RoomMode.OPEN_FLOOR, previousSpeaker = null, recorded = "reply").reason,
        )
        assertEquals(
            WakeReason.WHISPER,
            RoomWake.forRegenerate(writer, host, RoomMode.MENTION, previousSpeaker = host, recorded = "whisper").reason,
        )
        assertEquals(
            WakeReason.HOST,
            RoomWake.forRegenerate(host, host, RoomMode.OPEN_FLOOR, previousSpeaker = writer, recorded = "host").reason,
        )
        // A role that may stay quiet is not replayed: the regenerate path never reads a pass or a
        // reaction, so a member's own turn could post a literal "REACT 👍" or "PASS". It is derived.
        assertEquals(
            "a member's own turn comes back as a named turn",
            WakeReason.MENTIONED,
            RoomWake.forRegenerate(writer, host, RoomMode.MENTION, previousSpeaker = host, recorded = "chime").reason,
        )
        listOf("chime", "react", "wave", "open_floor", "handoff", "standup", "continued").forEach { recorded ->
            val wake = RoomWake.forRegenerate(writer, host, RoomMode.MENTION, previousSpeaker = host, recorded = recorded)
            assertEquals(recorded, WakeReason.MENTIONED, wake.reason)
            assertFalse(recorded, wake.reason.offersPass)
        }
        assertEquals(
            "none recorded (an older message): derived, never a role that may pass",
            WakeReason.MENTIONED,
            RoomWake.forRegenerate(writer, host, RoomMode.HOST_INVITES, previousSpeaker = host, recorded = null).reason,
        )
        assertEquals(
            "not a wake: derived, never a role that may pass",
            WakeReason.MENTIONED,
            RoomWake.forRegenerate(writer, host, RoomMode.OPEN_FLOOR, previousSpeaker = null, recorded = "duplicate").reason,
        )
        assertFalse(RoomWake.forRegenerate(writer, host, RoomMode.MENTION, previousSpeaker = host, recorded = "named").isLast)
    }
}
