package me.rerere.rikkahub.room

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * Wave 8 (ruling 1): someone else's turn in a bridged room reads the room through RoomHistory,
 * once, where it loads the room. Standup rounds are judged on the whole room, so any slice of it
 * (a compaction's kept tail, a context limit) loses a round's replies even when the standup itself
 * is not in the slice.
 */
class RoomHistoryTest {

    private val standup = UIMessage(
        role = MessageRole.USER,
        parts = listOf(UIMessagePart.Text("Morning standup.\n\nOverdue: Call the dentist")),
        appOrigin = RoomDaily.STANDUP_ORIGIN,
    )
    private val room = listOf(
        UIMessage.user("plan the week"), UIMessage.assistant("On it."),
        standup, UIMessage.assistant("Morning! Don't forget the dentist."), UIMessage.assistant("And the invoice."),
        UIMessage.user("book the flights"), UIMessage.assistant("Booked."),
    )

    private fun texts(messages: List<UIMessage>) = messages.map { it.toText() }

    @Test
    fun `a standup round is the standup and the replies up to the next user message`() {
        assertEquals(setOf(room[2].id, room[3].id, room[4].id), RoomHistory.standupRoundIds(room))
        assertEquals(listOf("plan the week", "On it.", "book the flights", "Booked."), texts(RoomHistory.forOthersTurn(room, room)))
    }

    @Test
    fun `a slice that starts inside a standup round loses its replies`() {
        val tail = room.subList(4, room.size)
        assertEquals(listOf("book the flights", "Booked."), texts(RoomHistory.forOthersTurn(tail, room)))
        val summary = UIMessage.user("[Summary] He planned the week.").copy(isSynthetic = true)
        assertEquals("a compacted view's summary is not the room's", listOf("[Summary] He planned the week.", "book the flights", "Booked."), texts(RoomHistory.forOthersTurn(listOf(summary) + tail, room)))
    }

    @Test
    fun `the round's plan reads the conversation without the standup rounds`() {
        val conversation = Conversation(assistantId = Uuid.random(), messageNodes = room.map { MessageNode(messages = listOf(it)) })
        assertEquals(listOf("plan the week", "On it.", "book the flights", "Booked."), texts(RoomHistory.forOthersTurn(conversation).currentMessages))
        val plain = Conversation(assistantId = Uuid.random(), messageNodes = room.take(2).map { MessageNode(messages = listOf(it)) })
        assertEquals("nothing to hide, nothing changed", plain, RoomHistory.forOthersTurn(plain))
    }
}
