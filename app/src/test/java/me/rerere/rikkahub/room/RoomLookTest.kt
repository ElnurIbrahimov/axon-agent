package me.rerere.rikkahub.room

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.ui.components.room.RingPresence
import me.rerere.rikkahub.ui.components.room.RoomAudience
import me.rerere.rikkahub.ui.components.room.RoomPhaseKind
import me.rerere.rikkahub.ui.components.room.StandingLine
import me.rerere.rikkahub.ui.components.room.duplicateAgentNames
import me.rerere.rikkahub.ui.components.room.picking
import me.rerere.rikkahub.ui.components.room.ringPresenceOf
import me.rerere.rikkahub.ui.components.room.roomAudience
import me.rerere.rikkahub.ui.components.room.roomElapsedSeconds
import me.rerere.rikkahub.ui.components.room.roomNamesShown
import me.rerere.rikkahub.ui.components.room.roomPhaseKind
import me.rerere.rikkahub.ui.components.room.roomReplyFolds
import me.rerere.rikkahub.ui.components.room.roomStandingIndex
import me.rerere.rikkahub.ui.components.room.roomStandingLines
import me.rerere.rikkahub.ui.components.room.showsLiveTray
import me.rerere.rikkahub.ui.components.room.uniqueAgentName
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/** The rules under the room's look: rings, phases, timers, the standing line, the fold, the To-line. */
class RoomLookTest {

    private val marianne = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001")
    private val rex = Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002")
    private val juno = Uuid.parse("cccccccc-0000-0000-0000-000000000003")
    private val names = mapOf(marianne to "Marianne", rex to "Rex", juno to "Juno")

    private fun owner(text: String) = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text(text)))

    private fun reply(speaker: Uuid, text: String = "ok", reason: String? = null) = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(UIMessagePart.Text(text)),
        speakerId = speaker,
        annotations = reason?.let { listOf(UIMessageAnnotation.RoomTurn(reason = it)) }.orEmpty(),
        finishedAt = kotlinx.datetime.LocalDateTime(2026, 11, 24, 10, 0),
    )

    // ---- rings ----

    @Test
    fun `each turn state has its ring`() {
        assertEquals(RingPresence.IDLE, ringPresenceOf(null))
        assertEquals("nobody started while the room picks", RingPresence.QUEUED, ringPresenceOf(null, picking = true))
        assertEquals(RingPresence.QUEUED, ringPresenceOf(MemberPresence(MemberState.QUEUED)))
        assertEquals(RingPresence.THINKING, ringPresenceOf(MemberPresence(MemberState.THINKING)))
        assertEquals(RingPresence.WORKING, ringPresenceOf(MemberPresence(MemberState.TOOL, toolName = "search_web")))
        assertEquals(RingPresence.WORKING, ringPresenceOf(MemberPresence(MemberState.WRITING)))
        assertEquals(RingPresence.DONE, ringPresenceOf(MemberPresence(MemberState.DONE)))
        assertEquals(RingPresence.DONE, ringPresenceOf(MemberPresence(MemberState.REACTED)))
        assertEquals(RingPresence.FAILED, ringPresenceOf(MemberPresence(MemberState.FAILED)))
        assertEquals(RingPresence.NEEDS_YOU, ringPresenceOf(MemberPresence(MemberState.NEEDS_YOU)))
        assertEquals(RingPresence.IDLE, ringPresenceOf(MemberPresence(MemberState.STOPPED)))
    }

    @Test
    fun `a pass with a held-back line is a raised hand, a plain pass or a skip is dimmed`() {
        assertEquals(RingPresence.RAISED_HAND, ringPresenceOf(MemberPresence(MemberState.PASSED, gist = "museum is closed Mondays")))
        assertEquals(RingPresence.PASSED, ringPresenceOf(MemberPresence(MemberState.PASSED)))
        assertEquals(RingPresence.PASSED, ringPresenceOf(MemberPresence(MemberState.PASSED, skipped = true)))
    }

    // ---- what a member is doing ----

    @Test
    fun `tools read as what he would call them`() {
        assertEquals(RoomPhaseKind.THINKING, roomPhaseKind(MemberState.THINKING, null))
        assertEquals(RoomPhaseKind.WRITING, roomPhaseKind(MemberState.WRITING, "search_web"))
        assertEquals(RoomPhaseKind.SEARCHING, roomPhaseKind(MemberState.TOOL, "search_web"))
        assertEquals(RoomPhaseKind.READING, roomPhaseKind(MemberState.TOOL, "web_fetch"))
        assertEquals(RoomPhaseKind.BROWSER, roomPhaseKind(MemberState.TOOL, "browser_click"))
        assertEquals(RoomPhaseKind.BOARD, roomPhaseKind(MemberState.TOOL, "room_board"))
        assertEquals(RoomPhaseKind.HANDING_OFF, roomPhaseKind(MemberState.TOOL, "room_delegate"))
        assertEquals(RoomPhaseKind.MEMORY, roomPhaseKind(MemberState.TOOL, "memory_search"))
        assertEquals(RoomPhaseKind.CALENDAR, roomPhaseKind(MemberState.TOOL, "mcp__google__calendar_list_events"))
        assertEquals(RoomPhaseKind.PHONE, roomPhaseKind(MemberState.TOOL, "tap"))
        assertEquals(RoomPhaseKind.TOOL, roomPhaseKind(MemberState.TOOL, "termux_run_command"))
        assertEquals(RoomPhaseKind.TOOL, roomPhaseKind(MemberState.TOOL, null))
    }

    @Test
    fun `the timer counts whole seconds and hides an unknown start`() {
        assertEquals(null, roomElapsedSeconds(0L, 10_000L))
        assertEquals(7L, roomElapsedSeconds(1_000L, 8_999L))
        assertEquals("a clock running behind never shows a negative time", 0L, roomElapsedSeconds(5_000L, 4_000L))
    }

    @Test
    fun `the live line names two and counts the rest`() {
        assertEquals(listOf("Rex", "Juno") to 1, roomNamesShown(listOf("Rex", "Juno", "Max")))
        assertEquals(listOf("Rex") to 0, roomNamesShown(listOf("Rex")))
    }

    @Test
    fun `the tray shows while the room picks, someone has nothing on screen, or replies are up next`() {
        assertFalse(RoomPresence().showsLiveTray())
        assertTrue(RoomPresence(phase = RoundPhase.PICKING).picking)
        assertTrue(RoomPresence(phase = RoundPhase.PICKING).showsLiveTray())
        assertTrue(RoomPresence(members = mapOf(rex to MemberPresence(MemberState.THINKING))).showsLiveTray())
        assertTrue(RoomPresence(phase = RoundPhase.WAVE, upNext = listOf(juno)).showsLiveTray())
        assertFalse("up next only counts while the round runs", RoomPresence(phase = RoundPhase.ENDED, upNext = listOf(juno)).showsLiveTray())
    }

    // ---- where the room stands ----

    @Test
    fun `the standing goes under the last reply of its round, only when two or more spoke`() {
        val question = owner("Gabala or Sheki?")
        val messages = listOf(owner("hi"), reply(marianne), question, reply(rex), RoomPass.marker(marianne), reply(juno), owner("thanks"), reply(rex))
        assertEquals(5, roomStandingIndex(messages, question.id.toString()))
        assertEquals("one voice is no standing", -1, roomStandingIndex(messages, messages[0].id.toString()))
        assertEquals(-1, roomStandingIndex(messages, Uuid.random().toString()))
        assertEquals(-1, roomStandingIndex(messages, null))
        val unanswered = owner("anyone?")
        assertEquals(-1, roomStandingIndex(listOf(unanswered), unanswered.id.toString()))
    }

    @Test
    fun `the standing leaves out its empty parts`() {
        assertEquals(
            listOf(StandingLine(StandingLine.Kind.AGREED, "Gabala"), StandingLine(StandingLine.Kind.WAITING, "you")),
            roomStandingLines(" Gabala ", "  ", "you"),
        )
        assertTrue(roomStandingLines("", "", "").isEmpty())
    }

    // ---- brevity ----

    @Test
    fun `only an agent's side talk and work fold`() {
        assertFalse("the host answers in full", roomReplyFolds(reply(rex, "a long answer", reason = WakeReason.HOST.wire)))
        assertFalse("an unmarked reply is not squeezed", roomReplyFolds(reply(rex, "a long answer")))
        assertTrue(roomReplyFolds(reply(rex, "a chime-in", reason = WakeReason.CHIME.wire)))
        assertTrue(roomReplyFolds(reply(rex, "a team step", reason = WakeReason.TASK_WORK.wire)))
        assertFalse(roomReplyFolds(owner("a long question")))
        assertFalse(roomReplyFolds(RoomPass.marker(rex)))
        assertFalse("a team task's answer is meant to be whole", roomReplyFolds(reply(rex, "answer", reason = "task_final")))
        assertFalse(roomReplyFolds(reply(marianne, "summary", reason = "summary")))
        val waiting = reply(rex).copy(
            parts = listOf(UIMessagePart.Tool(toolCallId = "t1", toolName = "send_sms", input = "{}", approvalState = ToolApprovalState.Pending)),
        )
        assertFalse("an OK he must give never hides", roomReplyFolds(waiting))
        assertTrue(
            "decided before it shows: a chime-in folds while it is written too",
            roomReplyFolds(reply(rex, "a chime-in", reason = WakeReason.CHIME.wire).copy(finishedAt = null)),
        )
    }

    // ---- names ----

    @Test
    fun `two agents with one name are flagged, any case`() {
        assertEquals(setOf("Default Assistant"), duplicateAgentNames(listOf("Default Assistant", "Rex", "default assistant ")))
        assertTrue(duplicateAgentNames(listOf("Rex", "Juno", "")).isEmpty())
    }

    @Test
    fun `a taken name gets the next free number`() {
        assertEquals("Penny", uniqueAgentName("Penny", listOf("Rex")))
        assertEquals("Penny 2", uniqueAgentName(" Penny", listOf("penny")))
        assertEquals("Penny 3", uniqueAgentName("Penny", listOf("Penny", "Penny 2")))
    }

    // ---- who the draft goes to ----

    private fun audience(draft: String, leadFirst: Boolean, smartPick: Boolean = false, members: List<Uuid> = listOf(marianne, rex, juno)) =
        roomAudience(
            draft = draft,
            members = members,
            hostId = marianne,
            names = names.filterKeys { it in members },
            voiceOf = { RoomVoice.NORMAL },
            leadFirst = leadFirst,
            smartPick = smartPick,
        )

    /** The To-line's audience after [messages], with the inputs the round itself reads. */
    private fun audienceAfter(messages: List<UIMessage>, draft: String): RoomAudience {
        val members = listOf(marianne, rex, juno)
        return roomAudience(
            draft = draft,
            members = members,
            hostId = marianne,
            names = names,
            voiceOf = { RoomVoice.NORMAL },
            leadFirst = true,
            smartPick = false,
            followUp = RoomFollowUp.target(messages, members, marianne, names, ownerName = ""),
            lastAgent = RoomFollowUp.lastAgent(messages, marianne),
        )
    }

    @Test
    fun `the To-line goes on with the member he was just talking to`() {
        val talk = listOf(owner("@Rex how was the trip?"), reply(rex, "Long, but fine. Barely slept."))
        assertEquals(RoomAudience.Named(listOf(rex)), audienceAfter(talk, "why so tired?"))
        // With nobody in particular before it, the host leads as before.
        assertTrue(audienceAfter(emptyList(), "why so tired?") is RoomAudience.LeadFirst)
    }

    @Test
    fun `an ok after a question shows the one who asked`() {
        val asked = listOf(owner("find me a hotel"), reply(marianne, "Found one in Gabala. Shall I book it?"))
        assertEquals(RoomAudience.Named(listOf(marianne)), audienceAfter(asked, "ok"))
        val told = listOf(owner("find me a hotel"), reply(marianne, "Booked the one in Gabala."))
        assertEquals("an ok to a statement needs no reply", RoomAudience.NoReply, audienceAfter(told, "ok"))
        // A whispered answer is not the last thing the room said.
        val whispered = asked + reply(rex, "Sure?", reason = RoomProjection.WHISPER_REASON)
        assertEquals(marianne to "Found one in Gabala. Shall I book it?", RoomFollowUp.lastAgent(whispered, marianne))
    }

    @Test
    fun `the To-line follows the room's own plan`() {
        assertEquals(RoomAudience.Everyone(listOf(marianne, rex, juno)), audience("@everyone what do you think?", leadFirst = true))
        assertEquals(RoomAudience.Everyone(listOf(marianne, rex)), audience("", leadFirst = false, members = listOf(marianne, rex)))
        assertEquals(RoomAudience.Picked(listOf(marianne, rex, juno)), audience("plan the weekend", leadFirst = false, smartPick = true))
        assertEquals(RoomAudience.Named(listOf(rex)), audience("@Rex check prices", leadFirst = false))
        assertEquals(RoomAudience.NoReply, audience("thanks!", leadFirst = true))
        val lead = audience("plan the weekend", leadFirst = true) as RoomAudience.LeadFirst
        assertEquals("unaddressed, the host leads", marianne, lead.lead)
        assertEquals("the others add only if they have something", listOf(rex, juno), lead.maybe)
        // Naming Rex asks Rex alone, lead first or not.
        assertEquals(RoomAudience.Named(listOf(rex)), audience("@Rex check prices", leadFirst = true))
    }
}
