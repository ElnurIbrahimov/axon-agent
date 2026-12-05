package me.rerere.rikkahub.room

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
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
}
