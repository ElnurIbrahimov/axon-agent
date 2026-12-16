package me.rerere.rikkahub.room

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * B7b, design §2.3: a crew task's cue in a one-to-one chat. A 1:1 turn has no room context, so the
 * cue rides the turn's own input as a synthetic user turn at its end; it is never written into the
 * chat (only the member's own assistant messages are), and a room turn carries none this way.
 */
class RoomMemberTurnCueTest {

    private val lead = Uuid.random()
    private val owner = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("Crew task: find the hours")))

    private fun turn(cue: String?, ownOpen: Set<Uuid> = emptySet()) = RoomMemberTurn(
        member = lead,
        wake = RoomWake(lead, isLast = false, reason = WakeReason.TASK_PLAN),
        kind = RoomMemberTurn.Kind.HOP,
        anchorId = owner.id,
        ownOpen = ownOpen,
        write = { },
        inlineCue = cue,
    )

    @Test
    fun `a one-to-one turn ends its input with the cue, as a synthetic user turn`() {
        val input = turn("## Team task: plan (you lead)").shapeInput(listOf(owner))
        assertEquals(owner, input.first())
        val cue = input.last()
        assertEquals(MessageRole.USER, cue.role)
        assertTrue(cue.isSynthetic)
        assertEquals("the crew's words, never his (ShellRisk)", me.rerere.rikkahub.data.ai.tools.CrewNotes.CREW_CUE_ORIGIN, cue.appOrigin)
        assertTrue(cue.toText(), cue.toText().contains("## Team task: plan (you lead)"))
    }

    @Test
    fun `a room turn's input is unchanged`() {
        assertEquals(listOf(owner), turn(null).shapeInput(listOf(owner)))
    }

    @Test
    fun `a turn carrying on its own message still ends with it`() {
        val mine = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("Working on it")))
        val input = turn("## Team task: your item #1a1b2c", ownOpen = setOf(mine.id)).shapeInput(listOf(owner, mine))
        assertEquals(mine.id, input.last().id)
        assertTrue(input.dropLast(1).last().isSynthetic)
    }

    @Test
    fun `the cue is never the member's own message, so it is never written`() {
        val t = turn("## Team task: plan (you lead)")
        val input = t.shapeInput(listOf(owner))
        val reply = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("Planned.")))
        assertEquals(listOf(reply.id), t.own(input + reply).map { it.id })
    }
}
