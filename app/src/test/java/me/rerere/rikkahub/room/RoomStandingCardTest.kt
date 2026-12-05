package me.rerere.rikkahub.room

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.ui.components.room.roomStandingShows
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/** The "Agreed · Disputed" card: only on a real disagreement, or once he asked for a sum-up. */
class RoomStandingCardTest {

    private fun standing(agreed: String = "Gabala", disputed: String = "", open: String = "") =
        RoomStanding(agreed = agreed, disputed = disputed, open = open, anchorId = "a")

    @Test
    fun `a real disagreement shows the card`() {
        assertTrue(roomStandingShows(standing(disputed = "dates: Rex wants May, Juno June"), summedUp = false))
    }

    @Test
    fun `agreement alone stays out of the way`() {
        assertFalse(roomStandingShows(standing(), summedUp = false))
        assertFalse(roomStandingShows(standing(open = "you: pick a date"), summedUp = false))
    }

    @Test
    fun `none in other words is not a disagreement`() {
        listOf("None", "none.", "Nothing", "N/A", "-", "—", "No disagreement", "nothing disputed", "无", "没有", "Yok", "нет")
            .forEach { said -> assertFalse(said, roomStandingShows(standing(disputed = said), summedUp = false)) }
    }

    @Test
    fun `after sum up the card shows even when they agree`() {
        assertTrue(roomStandingShows(standing(), summedUp = true))
    }

    @Test
    fun `an empty standing never shows`() {
        assertFalse(roomStandingShows(RoomStanding(anchorId = "a"), summedUp = true))
        assertFalse(roomStandingShows(null, summedUp = true))
    }

    @Test
    fun `a round is summed up once the host's summary is under it`() {
        val host = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001")
        val ask = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("Plan the weekend")))
        val reply = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("Hike.")), speakerId = host)
        val summary = reply.copy(
            id = Uuid.random(),
            annotations = listOf(UIMessageAnnotation.RoomTurn(reason = RoomSumUp.SUMMARY_REASON)),
        )
        val anchor = ask.id.toString()

        assertFalse(RoomSumUp.summedUp(listOf(ask, reply), anchor))
        assertTrue(RoomSumUp.summedUp(listOf(ask, reply, summary), anchor))
        // A summary of an older round does not count for the next one.
        val next = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("and Sunday?")))
        assertFalse(RoomSumUp.summedUp(listOf(ask, reply, summary, next, reply.copy(id = Uuid.random())), next.id.toString()))
    }
}
