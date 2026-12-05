package me.rerere.rikkahub.room

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/** Plan item 6: "Sum up" under a round where several members spoke. */
class RoomSumUpTest {

    private val host = Uuid.random()
    private val rex = Uuid.random()
    private val juno = Uuid.random()

    private fun owner(text: String, vararg annotations: UIMessageAnnotation) =
        UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text(text)), annotations = annotations.toList())

    private fun agent(who: Uuid?, text: String, reason: String = "wave") = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(UIMessagePart.Text(text)),
        speakerId = who,
        annotations = listOf(UIMessageAnnotation.RoomTurn(reason = reason)),
    )

    @Test
    fun `two voices after his message can be summed up`() {
        val ask = owner("Gabala or Quba?")
        assertEquals(ask.id, RoomSumUp.anchorOf(listOf(ask, agent(rex, "Gabala."), agent(null, "Quba, it's closer.")), host))
    }

    @Test
    fun `one voice, passes and folded copies are not a multi-voice round`() {
        val ask = owner("Gabala or Quba?")
        assertNull(RoomSumUp.anchorOf(listOf(ask, agent(rex, "Gabala.")), host))
        assertNull(RoomSumUp.anchorOf(listOf(ask, agent(rex, "Gabala."), RoomPass.marker(juno)), host))
        assertNull(RoomSumUp.anchorOf(listOf(ask, agent(rex, "Gabala."), agent(juno, "Gabala.", reason = "duplicate")), host))
    }

    @Test
    fun `a whispered round is never summed up`() {
        val whisper = UIMessageAnnotation.RoomTurn(reason = RoomProjection.WHISPER_REASON, addressedBy = rex.toString())
        val ask = owner("just between us", whisper)
        assertNull(RoomSumUp.anchorOf(listOf(ask, agent(rex, "Sure.", RoomProjection.WHISPER_REASON), agent(juno, "?")), host))
    }

    @Test
    fun `a round already summed up is not summed again, the next one is`() {
        val ask = owner("Gabala or Quba?")
        val round = listOf(ask, agent(rex, "Gabala."), agent(juno, "Quba."))
        val summed = round + agent(host, "Agreed: nothing. Disputed: Gabala vs Quba.", RoomSumUp.SUMMARY_REASON)
        assertNull(RoomSumUp.anchorOf(summed, host))
        val next = owner("Which hotel then?")
        assertEquals(next.id, RoomSumUp.anchorOf(summed + next + agent(rex, "Qafqaz.") + agent(juno, "Riverside."), host))
    }

    @Test
    fun `the host is told three lines and who waits`() {
        val note = RoomSumUp.note("Sam")
        assertTrue(note, note.contains("at most 3 short lines"))
        assertTrue(note, note.contains("what waits on Sam"))
        assertEquals("summary", RoomSumUp.SUMMARY_REASON)
    }
}
