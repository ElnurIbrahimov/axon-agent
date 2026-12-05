package me.rerere.rikkahub.room

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.ui.components.room.RoomThread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * B3, one real exchange in the open: a chime-in that pushes back on the lead gets the lead's one
 * comeback, by name (a short reply, or a 👍 on it). At most one per owner message, never a reply
 * to it, and only that turn may name the colleague and acknowledge them.
 */
class RoomComebackTest {

    private val marianne = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001")
    private val rex = Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002")
    private val juno = Uuid.parse("cccccccc-0000-0000-0000-000000000003")
    private val names = mapOf(marianne to "Marianne", rex to "Rex", juno to "Juno")

    private val leadAnswer = Uuid.parse("dddddddd-0000-0000-0000-000000000004")
    private val rexReply = Uuid.parse("dddddddd-0000-0000-0000-000000000005")
    private val junoReply = Uuid.parse("dddddddd-0000-0000-0000-000000000006")

    private val lead = MemberTurnResult(
        marianne, RoomWake(marianne, isLast = false, reason = WakeReason.HOST), TurnOutcome.Spoke, leadAnswer, "Try the Memmo Alfama.", 100,
    )

    private fun chime(member: Uuid, message: Uuid?, text: String, shownAt: Long?, outcome: TurnOutcome = TurnOutcome.Spoke) = MemberTurnResult(
        member, RoomWake(member, isLast = false, reason = WakeReason.CHIME, addressedBy = marianne), outcome, message, text, shownAt,
    )

    private val rexPushBack = chime(rex, rexReply, "The Alfama is loud at night; @Juno knows Chiado is calmer.", shownAt = 200)
    private val junoPushBack = chime(juno, junoReply, "It doubles its prices in June.", shownAt = 300)

    // ---- the trigger ----

    @Test
    fun `a push back that showed gets the lead's one comeback, by name, capped like side talk`() {
        val run = RoomLeadFirst.comeback(marianne, setOf(rex), listOf(lead, rexPushBack), used = false)
        assertNotNull(run)
        run!!
        assertEquals("the lead answers", marianne, run.wake.member)
        assertEquals(WakeReason.COMEBACK, run.wake.reason)
        assertEquals("addressed to the member who pushed back", rex, run.wake.addressedBy)
        assertEquals("a 👍 lands on the push back", rexReply, run.hopSource)
        assertEquals("it reads the round, the push back included", RoomMemberTurn.Kind.HOP, run.kind)
        assertEquals("their words, one line, no @", "The Alfama is loud at night; Juno knows Chiado is calmer.", run.note)
        assertEquals(RoomReplyLength.SIDE, RoomReplyLength.of(run.wake.reason))
        assertEquals(RoomReplyLength.SIDE, RoomReplyLength.ofWire(WakeReason.COMEBACK.wire))
        assertEquals(WakeReason.COMEBACK, wakeReasonOf("comeback"))
    }

    @Test
    fun `once per owner message - two push backs, the first shown gets it, the second gets none`() {
        val both = listOf(lead, junoPushBack, rexPushBack)
        val run = RoomLeadFirst.comeback(marianne, setOf(rex, juno), both, used = false)
        assertEquals("the first push back on screen", rex, run?.wake?.addressedBy)
        assertNull("the comeback was used: nothing for the second", RoomLeadFirst.comeback(marianne, setOf(rex, juno), both, used = true))
        assertNull(
            "nor after the comeback ran (it is not a push back)",
            RoomLeadFirst.comeback(
                marianne,
                setOf(rex, juno),
                both + MemberTurnResult(marianne, run!!.wake, TurnOutcome.Spoke, Uuid.random(), "Fair point, Rex — but…", 400),
                used = true,
            ),
        )
    }

    @Test
    fun `no comeback for a plain add, a push back that never showed as words, or the lead itself`() {
        assertNull("an add is not a push back", RoomLeadFirst.comeback(marianne, emptySet(), listOf(lead, rexPushBack), used = false))
        assertNull("Juno pushed back, Rex only added", RoomLeadFirst.comeback(marianne, setOf(juno), listOf(lead, rexPushBack), used = false))
        listOf(
            TurnOutcome.Passed, TurnOutcome.RaisedHand("Too loud."), TurnOutcome.Reacted, TurnOutcome.Duplicate,
            TurnOutcome.Parked, TurnOutcome.Failed(null), TurnOutcome.Stopped,
        ).forEach { outcome ->
            assertNull(outcome.toString(), RoomLeadFirst.comeback(marianne, setOf(rex), listOf(lead, rexPushBack.copy(outcome = outcome)), used = false))
        }
        assertNull("no message to answer", RoomLeadFirst.comeback(marianne, setOf(rex), listOf(lead, rexPushBack.copy(messageId = null)), used = false))
        assertNull("never the lead to itself", RoomLeadFirst.comeback(marianne, setOf(marianne), listOf(lead), used = false))
    }

    @Test
    fun `the comeback hands nothing on, and a push back never also asks the lead by name`() {
        val comeback = MemberTurnResult(marianne, RoomWake(marianne, isLast = false, reason = WakeReason.COMEBACK, addressedBy = rex), TurnOutcome.Spoke, Uuid.random(), "Fair point, @Rex?")
        val askRex = HopDetection.Hop(rex, "Fair point, @Rex?")
        assertEquals("no reply to the comeback", HopDetection.None, RoomLeadFirst.handsOn(comeback, askRex, marianne, setOf(rex)))
        assertEquals(HopDetection.None, RoomLeadFirst.handsOn(comeback, HopDetection.NeedsOwner("@Sam ok?"), marianne, setOf(rex)))

        val asksLead = HopDetection.Hop(marianne, "@Marianne why not Chiado?")
        assertEquals("the comeback is its one answer", HopDetection.None, RoomLeadFirst.handsOn(rexPushBack, asksLead, marianne, setOf(rex)))
        val asksJuno = HopDetection.Hop(juno, "@Juno knows Chiado is calmer?")
        assertEquals("asking another colleague still hands off", asksJuno, RoomLeadFirst.handsOn(rexPushBack, asksJuno, marianne, setOf(rex)))
        assertEquals("an add may still ask the lead", asksLead, RoomLeadFirst.handsOn(rexPushBack, asksLead, marianne, emptySet()))
        val rexLaterHop = rexPushBack.copy(wake = rexPushBack.wake.copy(reason = WakeReason.ADDRESSED))
        assertEquals("only the push back itself loses its ask", asksLead, RoomLeadFirst.handsOn(rexLaterHop, asksLead, marianne, setOf(rex)))
    }

    // ---- the comeback turn ----

    private fun comebackCue(note: String? = "The Alfama is loud at night.") = RoomPreamble.cue(
        RoomCue(WakeReason.COMEBACK, ownerName = "Sam", leadName = "Marianne", addressedByName = "Rex", note = note)
    )

    @Test
    fun `the comeback turn may name the colleague and acknowledge them, briefly, or just react`() {
        val text = comebackCue()
        assertTrue(text, text.contains("Rex pushed back on your answer: \"The Alfama is loud at night.\""))
        assertTrue(text, text.contains("Answer Rex once, by name, in 1-2 sentences"))
        assertTrue(text, text.contains("\"Fair point, Rex — but…\""))
        assertTrue(text, text.contains("answer only REACT 👍"))
        assertTrue(text, text.contains("do not write @Name"))
        assertFalse(text, text.contains("PASS"))
        assertTrue("no quote: still named", comebackCue(note = null).contains("Rex pushed back on your answer above."))
        assertTrue("a react or a pass is never posted as words", WakeReason.COMEBACK.offersPass)
    }

    @Test
    fun `every other turn keeps the no-greeting, no-thanks rules`() {
        val roster = listOf(RoomMemberCard(marianne, "Marianne", isLead = true), RoomMemberCard(rex, "Rex"))
        val rules = RoomPreamble.build(self = marianne, roster = roster, ownerName = "Sam", mode = RoomMode.MENTION, wave = true)
        assertTrue(rules, rules.contains("no greetings, no summaries, no restating what a colleague said, no thanking colleagues"))
        WakeReason.entries.filter { it != WakeReason.COMEBACK }.forEach { reason ->
            val cue = RoomPreamble.cue(RoomCue(reason, ownerName = "Sam", leadName = "Marianne", addressedByName = "Rex"))
            assertFalse(reason.name, cue.contains("Fair point"))
            assertFalse(reason.name, cue.contains("by name, in 1-2 sentences"))
        }
    }

    @Test
    fun `a thumbs-up lands on the push back, words post, and a pass is only silence`() {
        val wake = RoomWake(marianne, isLast = false, reason = WakeReason.COMEBACK, addressedBy = rex)
        val shown = listOf(CommittedReply(marianne, leadAnswer, "Try the Memmo Alfama."), CommittedReply(rex, rexReply, "The Alfama is loud at night."))
        fun decide(text: String) = RoomCommit.decide(text, false, RoomCommit.judged(wake), "Marianne", names, shown, hopSource = rexReply)
        assertEquals(CommitDecision.React(rexReply, "👍", "react"), decide("REACT 👍"))
        assertEquals(CommitDecision.React(rexReply, "👍", "react"), decide("👍"))
        assertEquals(CommitDecision.Post, decide("Fair point, Rex — but the Memmo has double glazing."))
        assertEquals(CommitDecision.Silent, decide("PASS"))
        assertFalse(RoomCommit.speaks("REACT 👍", false, RoomCommit.judged(wake), "Marianne", names))
        assertEquals("a silent comeback is no raised hand", TurnOutcome.Passed, RoomLeadFirst.silence(wake, "The Alfama is loud at night."))
    }

    @Test
    fun `the comeback shows as answering the colleague`() {
        val message = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("Fair point, Rex — but the Memmo has double glazing.")),
            speakerId = marianne,
            annotations = listOf(UIMessageAnnotation.RoomTurn(reason = WakeReason.COMEBACK.wire, addressedBy = rex.toString())),
        )
        assertEquals(rex, RoomThread.asker(message))
    }

    @Test
    fun `a round has room for a lead taking over, the members he named, the chime-ins and the comeback`() {
        assertTrue(RoomRoundEngine.MAX_PHASES >= 5)
    }
}
