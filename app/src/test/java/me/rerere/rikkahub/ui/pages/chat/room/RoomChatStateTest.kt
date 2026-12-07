package me.rerere.rikkahub.ui.pages.chat.room

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.room.RoomComposerMode
import me.rerere.rikkahub.room.RoomProjection
import me.rerere.rikkahub.ui.components.room.RoomComposerArm
import me.rerere.rikkahub.ui.components.room.RoomReplyTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import kotlin.uuid.Uuid

/** A swipe right on a room message: what the composer answers next, and what stays armed. */
class RoomChatStateTest {

    private val sam = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001")
    private val dana = Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002")
    private val leonie = Uuid.parse("cccccccc-0000-0000-0000-000000000003")

    private fun answer(speaker: Uuid?, text: String, whisperedTo: Uuid? = null) = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(UIMessagePart.Text(text)),
        speakerId = speaker,
        annotations = whisperedTo?.let {
            listOf(UIMessageAnnotation.RoomTurn(reason = RoomProjection.WHISPER_REASON, addressedBy = it.toString()))
        }.orEmpty(),
    )

    @Test
    fun `a swipe on a member's answer makes it the reply, with a one-line snippet`() {
        val arm = RoomComposerArm()
        val message = answer(dana, "Sheki\nfor the old town")

        val reply = arm.swipeReply(message, hostId = sam, current = null)

        assertEquals(RoomReplyTarget(messageId = message.id, speakerId = dana, snippet = "Sheki for the old town"), reply)
        assertNull("nothing gets armed", arm.mode)
    }

    @Test
    fun `the snippet stops at 120 characters`() {
        val reply = RoomComposerArm().swipeReply(answer(dana, "a".repeat(300)), hostId = sam, current = null)

        assertEquals(120, reply?.snippet?.length)
    }

    @Test
    fun `an answer with no speaker is the host's`() {
        val reply = RoomComposerArm().swipeReply(answer(null, "Fine by me"), hostId = sam, current = null)

        assertEquals(sam, reply?.speakerId)
    }

    @Test
    fun `the reply takes the place of an armed public mode`() {
        listOf(RoomComposerMode.Everyone, RoomComposerMode.Decide, RoomComposerMode.TeamTask).forEach { mode ->
            val arm = RoomComposerArm()
            arm.arm(mode)

            val reply = arm.swipeReply(answer(leonie, "Gabala"), hostId = sam, current = null)

            assertEquals("$mode gives way", leonie, reply?.speakerId)
            assertNull("$mode is no longer armed", arm.mode)
        }
    }

    @Test
    fun `an armed whisper stays and the swipe changes nothing`() {
        val arm = RoomComposerArm()
        arm.arm(RoomComposerMode.Whisper(dana))
        val earlier = RoomReplyTarget(messageId = Uuid.random(), speakerId = leonie, snippet = "earlier")

        val reply = arm.swipeReply(answer(leonie, "Gabala"), hostId = sam, current = earlier)

        assertSame("the reply he had stays", earlier, reply)
        assertEquals(RoomComposerMode.Whisper(dana), arm.mode)
    }

    @Test
    fun `a swipe on a whispered answer whispers back to its member and drops the reply`() {
        val arm = RoomComposerArm()
        arm.arm(RoomComposerMode.Decide)
        val earlier = RoomReplyTarget(messageId = Uuid.random(), speakerId = leonie, snippet = "earlier")

        val reply = arm.swipeReply(answer(dana, "Only you should see this", whisperedTo = dana), hostId = sam, current = earlier)

        assertNull(reply)
        assertEquals(RoomComposerMode.Whisper(dana), arm.mode)
    }

    @Test
    fun `a whispered answer with no speaker whispers back to the host`() {
        val arm = RoomComposerArm()

        val reply = arm.swipeReply(answer(null, "Between us", whisperedTo = sam), hostId = sam, current = null)

        assertNull(reply)
        assertEquals(RoomComposerMode.Whisper(sam), arm.mode)
    }
}
