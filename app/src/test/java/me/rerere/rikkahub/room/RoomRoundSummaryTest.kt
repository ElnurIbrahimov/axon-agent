package me.rerere.rikkahub.room

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * audit/rooms P4 - who took part in the last round, for the one-member room's avatar stack.
 * (The round's counts and cost left the strip: a room hides its meters. How a round ended is the
 * closing line's, see RoomClosingLineTest.)
 */
class RoomRoundSummaryTest {

    private val host = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001")
    private val coder = Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002")
    private val writer = Uuid.parse("cccccccc-0000-0000-0000-000000000003")

    private fun user(text: String) = UIMessage(
        role = MessageRole.USER,
        parts = listOf(UIMessagePart.Text(text)),
    )

    private fun said(member: Uuid, text: String) = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(UIMessagePart.Text(text)),
        speakerId = member,
    )

    @Test
    fun `the last round speakers keep transcript order for the avatar stack`() {
        val speakers = listOf(
            user("go"),
            said(coder, "one"),
            said(host, "two"),
            RoomPass.marker(writer),
        ).lastRoundSpeakers()
        assertEquals(listOf(coder, host, writer), speakers)
    }

    @Test
    fun `a one-to-one chat has no room speakers`() {
        // No speaker tag at all: nothing to attribute, nothing to dim.
        val speakers = listOf(
            user("hi"),
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("hello"))),
        ).lastRoundSpeakers()
        assertEquals(emptyList<Uuid>(), speakers)
    }

    @Test
    fun `a member that waited on his OK and carried on no longer holds the closing line`() {
        val anchor = user("Send Rex's note")
        val lead = said(host, "Sent.")
        val parked = said(coder, "Booked it.")
        val messages = listOf(anchor, lead, parked)
        val record = RoomRoundRecord(
            anchorId = anchor.id.toString(),
            outcomes = listOf(RoomMemberOutcome(host.toString(), "spoke"), RoomMemberOutcome(coder.toString(), "parked")),
        )
        assertEquals("parked: no line yet", null, RoomRoundSummary.of(record, messages, host))

        val resumed = record.resumed(coder, parked.id, "spoke", messages)
        assertEquals("spoke", resumed.outcomes.single { it.member == coder.toString() }.outcome)
        assertTrue(RoomRoundSummary.of(resumed, messages, host) != null)
        assertEquals("failed", record.resumed(coder, parked.id, "failed", messages).outcomes.single { it.member == coder.toString() }.outcome)
        assertEquals("passed", record.resumed(coder, parked.id, "passed", messages).outcomes.single { it.member == coder.toString() }.outcome)

        val later = user("and now?")
        val older = record.copy(anchorId = later.id.toString())
        assertEquals("a message from an earlier round leaves this record alone", older, older.resumed(coder, parked.id, "spoke", messages + later))
        assertEquals("a member that was not parked is left alone", record, record.resumed(host, lead.id, "failed", messages))
    }
}
