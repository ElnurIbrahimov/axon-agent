package me.rerere.rikkahub.room

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.ui.components.room.roomFoldCut
import me.rerere.rikkahub.ui.components.room.roomReplyFolds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * B1 - the host answers in full. One rule per role decides both the output cap and the fold, from
 * the wake alone, so it is known before the reply shows.
 */
class RoomReplyLengthTest {

    private val rex = Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002")
    private val question = "Which hotel near the old town, and why?"
    private val cap = RoomOutputCap.CHAT_TOKENS

    private fun reply(reason: WakeReason?, finished: Boolean = true) = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(UIMessagePart.Text("a long answer")),
        speakerId = rex,
        annotations = reason?.let { listOf(UIMessageAnnotation.RoomTurn(reason = it.wire)) }.orEmpty(),
        finishedAt = if (finished) kotlinx.datetime.LocalDateTime(2026, 11, 25, 10, 0) else null,
    )

    /** Answered as in a 1:1 chat: the member's own cap, and never folded. */
    private fun assertFull(role: String, reason: WakeReason) {
        assertEquals(role, RoomReplyLength.FULL, RoomReplyLength.of(reason))
        assertNull(role, RoomOutputCap.capFor(reason, question, current = null))
        assertEquals(role, 8_000, RoomOutputCap.capFor(reason, question, current = 8_000))
        assertFalse("$role never folds", roomReplyFolds(reply(reason)))
        assertFalse("$role never folds while it is written either", roomReplyFolds(reply(reason, finished = false)))
    }

    /** Side talk: the small cap, and folded from its first word. */
    private fun assertSide(role: String, reason: WakeReason) {
        assertEquals(role, RoomReplyLength.SIDE, RoomReplyLength.of(reason))
        assertEquals(role, cap, RoomOutputCap.capFor(reason, question, current = null))
        assertTrue("$role folds", roomReplyFolds(reply(reason)))
        assertTrue("$role folds before it is done: it never snaps shut", roomReplyFolds(reply(reason, finished = false)))
    }

    @Test
    fun `the host answers in full`() = assertFull("host", WakeReason.HOST)

    @Test
    fun `a member he named answers in full`() {
        assertFull("named", WakeReason.MENTIONED)
        assertFull("@everyone", WakeReason.EVERYONE)
    }

    @Test
    fun `a reply to his reply answers in full`() = assertFull("reply-to", WakeReason.REPLY)

    @Test
    fun `a whisper answers in full`() = assertFull("whisper", WakeReason.WHISPER)

    @Test
    fun `a raised hand he let in answers in full`() = assertFull("raised hand", WakeReason.RAISED_HAND)

    @Test
    fun `a chime-in stays short`() = assertSide("chime-in", WakeReason.CHIME)

    @Test
    fun `a hand-off stays short`() {
        assertSide("invited", WakeReason.INVITED)
        assertSide("addressed", WakeReason.ADDRESSED)
    }

    @Test
    fun `the room's other side talk stays short`() {
        listOf(WakeReason.OPEN_FLOOR, WakeReason.REACT, WakeReason.STANDUP).forEach { assertSide(it.name, it) }
    }

    @Test
    fun `a blind wave answers uncapped, folded`() {
        // All at once, nobody leads: each answer is uncapped; the fold keeps the room readable.
        assertEquals(RoomReplyLength.WORK, RoomReplyLength.of(WakeReason.WAVE))
        assertNull(RoomOutputCap.capFor(WakeReason.WAVE, question, current = null))
        assertEquals(8_000, RoomOutputCap.capFor(WakeReason.WAVE, question, current = 8_000))
        assertTrue(roomReplyFolds(reply(WakeReason.WAVE, finished = false)))
    }

    @Test
    fun `a team step runs as long as it needs and folds, its plan and answer stay whole`() {
        listOf(WakeReason.TASK_WORK, WakeReason.TASK_CHECK, WakeReason.TASK_REVIEW, WakeReason.CONTINUED, WakeReason.PANEL_STANCE)
            .forEach { reason ->
                assertEquals(reason.name, RoomReplyLength.WORK, RoomReplyLength.of(reason))
                assertNull(reason.name, RoomOutputCap.capFor(reason, question, current = null))
                assertTrue(reason.name, roomReplyFolds(reply(reason)))
                assertTrue("${reason.name} folds before it is done", roomReplyFolds(reply(reason, finished = false)))
            }
        listOf(WakeReason.TASK_PLAN, WakeReason.TASK_FINAL, WakeReason.PANEL_SYNTHESIS).forEach { assertFull(it.name, it) }
    }

    @Test
    fun `a capped role always folds, and every role reads the same from its wire`() {
        WakeReason.entries.forEach { reason ->
            val length = RoomReplyLength.of(reason)
            if (length.capped) assertTrue(reason.name, length.folds)
            assertEquals(reason.name, length, RoomReplyLength.ofWire(reason.wire))
        }
        assertEquals("a 1:1 turn has no wake", RoomReplyLength.FULL, RoomReplyLength.of(null))
        assertEquals("an unmarked reply is not squeezed", RoomReplyLength.FULL, RoomReplyLength.ofWire(null))
        assertEquals(RoomReplyLength.FULL, RoomReplyLength.ofWire("something new"))
        assertFalse(roomReplyFolds(reply(null)))
    }

    @Test
    fun `the detail phrases still work and are no longer needed`() {
        assertNull(RoomOutputCap.capFor(WakeReason.HOST, "hm?", current = null))
        assertNull(RoomOutputCap.capFor(WakeReason.CHIME, "explain it in detail", current = null))
        assertEquals(cap, RoomOutputCap.capFor(WakeReason.CHIME, "hm?", current = null))
    }

    // ---- the fold never snaps shut ----

    @Test
    fun `an arriving reply is cut at the fold, an already settled one only well past it`() {
        val limit = 800
        assertEquals("short enough: whole", -1, roomFoldCut(height = 700, limit = limit, live = true))
        assertEquals("live: cut as soon as it passes the fold", limit, roomFoldCut(height = 801, limit = limit, live = true))
        assertEquals("settled on arrival, a line or two over: whole", -1, roomFoldCut(height = 900, limit = limit, live = false))
        assertEquals("settled on arrival, well over: cut", limit, roomFoldCut(height = 2_000, limit = limit, live = false))
    }

    @Test
    fun `an arriving reply only ever shows more, never less`() {
        val limit = 800
        // A reply streams in to each of these heights (the fold latches "live", so it stays live).
        listOf(500, 801, 950, 1_000, 1_001, 1_600, 4_000).forEach { final ->
            var shown = 0
            (0..final step 25).plus(final).forEach { height ->
                val cut = roomFoldCut(height, limit, live = true)
                val visible = if (cut < 0) height else cut
                assertTrue("at $height of $final: never less than before", visible >= shown)
                shown = visible
            }
        }
    }
}
