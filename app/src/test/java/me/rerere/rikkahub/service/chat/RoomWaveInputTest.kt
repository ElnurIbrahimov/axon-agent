package me.rerere.rikkahub.service.chat

import kotlinx.datetime.LocalDateTime
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.room.RoomAddressing
import me.rerere.rikkahub.room.RoomInTurn
import me.rerere.rikkahub.room.RoomMode
import me.rerere.rikkahub.room.RoomProjection
import me.rerere.rikkahub.room.RoomTurnPlan
import me.rerere.rikkahub.room.RoomWake
import me.rerere.rikkahub.room.WakeReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * Who answers his newest message in a room, read off the transcript with no model call: his quick
 * burst as one message, the member he replied or whispered to, the last member who spoke and who
 * spoke most recently. Whom the message is for can also come in already read by the room's
 * router, and then it decides who answers first.
 */
class RoomWaveInputTest {

    private val marianne = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001")
    private val rex = Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002")
    private val vera = Uuid.parse("cccccccc-0000-0000-0000-000000000003")
    private val roster = listOf(marianne, rex, vera)
    private val names = mapOf(marianne to "Marianne", rex to "Rex", vera to "Vera")

    private fun at(second: Int) = LocalDateTime(2026, 11, 25, 10, second / 60, second % 60)

    private fun owner(text: String, second: Int, vararg annotations: UIMessageAnnotation) = UIMessage(
        role = MessageRole.USER,
        parts = listOf(UIMessagePart.Text(text)),
        annotations = annotations.toList(),
        createdAt = at(second),
    )

    private fun member(who: Uuid, text: String, second: Int) = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(UIMessagePart.Text(text)),
        speakerId = who,
        createdAt = at(second),
    )

    private fun room(vararg messages: UIMessage) = Conversation(
        assistantId = marianne,
        messageNodes = messages.map { MessageNode(messages = listOf(it)) },
        participants = listOf(rex, vera),
        roomMode = RoomMode.OPEN_FLOOR,
    )

    private fun read(conversation: Conversation) = roomWaveInput(
        conversation = conversation,
        anchor = conversation.currentMessages.last { RoomProjection.isOwnerTurn(it) },
        roster = roster,
        host = marianne,
        names = names,
        owner = "Sam",
        capReached = false,
    )

    private fun turns(plan: RoomTurnPlan) = (plan as RoomTurnPlan.Turns).wakes

    @Test
    fun `his quick burst is one message, and the router may read it as for the member he was talking to`() {
        val input = read(
            room(
                owner("@Rex which hotel?", 0),
                member(rex, "The Memmo.", 5),
                owner("and the price?", 60),
                owner("is it near the river?", 63),
            ),
        )

        assertEquals("and the price?\nis it near the river?", input.text)
        assertEquals(rex to "The Memmo.", input.lastAgent)
        assertEquals("who spoke, the most recent first", listOf(rex), input.recentSpeakers)
        assertNull(input.replyTo)
        assertNull(input.whisperTo)
        assertNull(input.addressing)
        // No hard rule: by its words alone it is for nobody in particular; the host answers first,
        // then Vera, who has not spoken yet, then Rex.
        assertEquals(listOf(marianne, vera, rex), turns(RoomInTurn.plan(input)).map { it.member })
        val routed = turns(RoomInTurn.plan(input.copy(addressing = RoomAddressing(named = listOf(rex)))))
        assertEquals(RoomWake(rex, isLast = false, reason = WakeReason.MENTIONED), routed.first())
        assertEquals(listOf(marianne, vera), routed.drop(1).map { it.member })
    }

    @Test
    fun `a swipe-reply and a whisper are read off his message`() {
        val said = member(vera, "Baixa is flatter.", 5)
        val reply = owner(
            "why?",
            60,
            UIMessageAnnotation.RoomTurn(reason = RoomProjection.REPLY_REASON, addressedBy = vera.toString(), target = said.id.toString()),
        )
        val replied = read(room(owner("Where should we stay?", 0), said, reply))
        assertEquals(vera, replied.replyTo)
        assertNull(replied.whisperTo)
        assertEquals("the others stay out", listOf(RoomWake(vera, isLast = false, reason = WakeReason.REPLY)), turns(RoomInTurn.plan(replied)))

        val whisper = owner("psst", 60, UIMessageAnnotation.RoomTurn(reason = RoomProjection.WHISPER_REASON, addressedBy = rex.toString()))
        val whispered = read(room(owner("Where should we stay?", 0), said, whisper))
        assertEquals(rex, whispered.whisperTo)
        assertNull(whispered.replyTo)
        assertEquals(
            RoomTurnPlan.Turns(listOf(RoomWake(rex, isLast = false, reason = WakeReason.WHISPER))),
            RoomInTurn.plan(whispered),
        )
    }

    @Test
    fun `with nothing read elsewhere, whom it is for comes from his words`() {
        val input = read(room(owner("@Rex where?", 0)))

        assertNull(input.addressing)
        assertEquals(RoomAddressing(named = listOf(rex)), RoomInTurn.addressing(input))
        assertEquals(
            RoomTurnPlan.Turns(listOf(RoomWake(rex, isLast = false, reason = WakeReason.MENTIONED))),
            RoomInTurn.plan(input),
        )
    }

    @Test
    fun `whom it is for, read elsewhere, decides who answers first`() {
        val input = read(room(owner("Where should we stay?", 0)))
        // His words name nobody: the host answers first.
        assertEquals(WakeReason.HOST, turns(RoomInTurn.plan(input)).first().reason)

        val routed = turns(RoomInTurn.plan(input.copy(addressing = RoomAddressing(named = listOf(vera)))))
        assertEquals(RoomWake(vera, isLast = false, reason = WakeReason.MENTIONED), routed.first())
        assertEquals(listOf(marianne, rex), routed.drop(1).map { it.member })
        assertEquals(roster, turns(RoomInTurn.plan(input.copy(addressing = RoomAddressing(everyone = true)))).map { it.member })
        assertEquals(
            "nobody in particular: the host answers first",
            marianne,
            turns(RoomInTurn.plan(input.copy(addressing = RoomAddressing()))).first().member,
        )
    }

    @Test
    fun `a greeting read elsewhere is answered by everyone in any room, and a whisper still goes to one`() {
        val input = read(room(owner("Where should we stay?", 0))).copy(addressing = RoomAddressing(greeting = true))

        assertEquals(
            roster.map { RoomWake(it, isLast = false, reason = WakeReason.WAVE, greeting = true) },
            turns(RoomInTurn.plan(input)),
        )
        assertEquals(
            RoomTurnPlan.Turns(listOf(RoomWake(rex, isLast = false, reason = WakeReason.WHISPER))),
            RoomInTurn.plan(input.copy(whisperTo = rex, addressing = RoomAddressing(everyone = true))),
        )
    }
}
