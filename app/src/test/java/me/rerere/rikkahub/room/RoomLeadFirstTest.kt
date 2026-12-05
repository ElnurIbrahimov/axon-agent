package me.rerere.rikkahub.room

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * Lead first (Rooms v3): one member answers, the others read it and add, disagree, react or stay
 * quiet. Blind answers stay for @everyone and "Decide:". The planner, the hand-over after the lead,
 * the To-line's audience and the small rules around them.
 */
class RoomLeadFirstTest {

    private val marianne = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001")
    private val rex = Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002")
    private val juno = Uuid.parse("cccccccc-0000-0000-0000-000000000003")
    private val names = mapOf(marianne to "Marianne", rex to "Rex", juno to "Juno")
    private val roster = listOf(marianne, rex, juno)

    private fun input(
        text: String,
        leadFirst: Boolean = true,
        voices: Map<Uuid, RoomVoice> = emptyMap(),
        members: List<Uuid> = roster,
    ) = WaveInput(
        text = text,
        members = members,
        hostId = marianne,
        names = names,
        ownerName = "Sam",
        voiceOf = { voices[it] ?: RoomVoice.NORMAL },
        leadFirst = leadFirst,
    )

    private fun plan(input: WaveInput) = RoomWavePlanner.plan(input) as WavePlan.Wake

    // ---- the plan ----

    @Test
    fun `an unaddressed message - the host leads, the others chime in after reading it`() {
        val plan = plan(input("Where should we stay in Gabala?"))
        assertEquals(listOf(RoomWake(marianne, isLast = false, reason = WakeReason.HOST, othersDue = true)), plan.wakes)
        assertEquals(listOf(rex, juno), plan.chimes.map { it.member })
        assertTrue(plan.chimes.all { it.reason == WakeReason.CHIME && it.addressedBy == marianne })
    }

    @Test
    fun `a host who speaks only when named - the first member who speaks unasked leads`() {
        val plan = plan(input("Where should we stay?", voices = mapOf(marianne to RoomVoice.NAMED_ONLY)))
        assertEquals(rex, plan.wakes.single().member)
        assertEquals(listOf(juno), plan.chimes.map { it.member })
    }

    @Test
    fun `the member named leads, a member named too answers after it, nobody else chimes in`() {
        val one = plan(input("@Rex where should we stay?"))
        assertEquals(listOf(RoomWake(rex, isLast = false, reason = WakeReason.MENTIONED)), one.wakes)
        assertTrue("naming Rex asks Rex alone", one.chimes.isEmpty())

        val two = plan(input("@Rex @Juno compare the two hotels"))
        assertEquals(rex, two.wakes.single().member)
        assertEquals(listOf(juno to WakeReason.MENTIONED), two.chimes.map { it.member to it.reason })
        assertTrue(two.chimes.all { it.addressedBy == rex })
    }

    @Test
    fun `members who speak only when named never chime in`() {
        val plan = plan(input("where should we stay?", voices = mapOf(juno to RoomVoice.NAMED_ONLY)))
        assertTrue(juno !in plan.chimes.map { it.member })
    }

    @Test
    fun `a reply to one member - that member leads`() {
        val plan = plan(input("why that one?").copy(replyTo = juno))
        assertEquals(listOf(RoomWake(juno, isLast = false, reason = WakeReason.REPLY)), plan.wakes)
        assertTrue("a reply is for that member alone", plan.chimes.isEmpty())
    }

    @Test
    fun `everyone and decide stay blind, and so does the room with the setting off`() {
        listOf("@everyone vote: Gabala or Sheki?", "Decide: Gabala or Sheki?").forEach { text ->
            val plan = plan(input(text))
            assertEquals(text, setOf(WakeReason.EVERYONE), plan.wakes.map { it.reason }.toSet())
            assertEquals(text, roster, plan.wakes.map { it.member })
            assertTrue(text, plan.chimes.isEmpty())
        }
        val off = plan(input("Where should we stay?", leadFirst = false))
        assertEquals(roster, off.wakes.map { it.member })
        assertEquals(setOf(WakeReason.WAVE), off.wakes.map { it.reason }.toSet())
        assertTrue(off.chimes.isEmpty())
    }

    @Test
    fun `over the cap, an ok to a question and a whisper wake one member with no chime-ins`() {
        assertTrue(plan(input("Where?").copy(capReached = true)).chimes.isEmpty())
        assertTrue(plan(input("ok").copy(lastAgent = rex to "Shall I book it?")).chimes.isEmpty())
        assertTrue(plan(input("thoughts?").copy(whisperTo = rex)).chimes.isEmpty())
    }

    // ---- the quick pick ----

    @Test
    fun `the pick narrows an unaddressed message to three or more at once, never a named one or a lead-first round`() {
        assertTrue("lead first: the one call after the lead decides", RoomWavePlanner.pickCandidates(plan(input("Where should we stay?"))).isEmpty())
        assertEquals(roster, RoomWavePlanner.pickCandidates(plan(input("Where should we stay?", leadFirst = false))))
        assertTrue(RoomWavePlanner.pickCandidates(plan(input("Where?", members = listOf(marianne, rex), leadFirst = false))).isEmpty())
        assertTrue(RoomWavePlanner.pickCandidates(plan(input("@Rex where?"))).isEmpty())
        assertTrue(RoomWavePlanner.pickCandidates(plan(input("@everyone where?"))).isEmpty())
    }

    // ---- after the lead ----

    private val leadAnswer = Uuid.parse("dddddddd-0000-0000-0000-000000000004")
    private fun result(member: Uuid, outcome: TurnOutcome) =
        MemberTurnResult(member, RoomWake(member, isLast = false, reason = WakeReason.HOST), outcome, messageId = leadAnswer, text = "Riviera.")

    private val waiting = listOf(
        RoomWake(juno, isLast = false, reason = WakeReason.MENTIONED, addressedBy = marianne),
        RoomWake(rex, isLast = false, reason = WakeReason.CHIME, addressedBy = marianne),
    )

    @Test
    fun `once the lead answered, everyone waiting reads it and goes at once`() {
        val next = RoomLeadFirst.after(marianne, result(marianne, TurnOutcome.Spoke), waiting, lines = null) as RoomLeadFirst.Next.Chime
        assertEquals(listOf(juno, rex), next.runs.map { it.wake.member })
        assertTrue("they read the round, the lead's answer included", next.runs.all { it.kind == RoomMemberTurn.Kind.HOP })
        assertTrue(next.runs.all { it.wake.addressedBy == marianne })
        assertTrue("an agreeing chime-in reacts on the lead's answer", next.runs.all { it.hopSource == leadAnswer })
    }

    @Test
    fun `a chime-in with nothing to add stays out, never a member the owner named`() {
        val next = RoomLeadFirst.after(marianne, result(marianne, TurnOutcome.Spoke), waiting, lines = emptyMap()) as RoomLeadFirst.Next.Chime
        assertEquals(listOf(juno), next.runs.map { it.wake.member })
        assertEquals(RoomLeadFirst.Next.Done, RoomLeadFirst.after(marianne, result(marianne, TurnOutcome.Spoke), waiting.drop(1), lines = emptyMap()))
    }

    @Test
    fun `a lead that failed hands the lead on, and stopped or parked ends it`() {
        val heir = RoomLeadFirst.after(marianne, result(marianne, TurnOutcome.Failed(IllegalStateException("no model"))), waiting.reversed(), null)
        heir as RoomLeadFirst.Next.NewLead
        assertEquals(RoomWake(rex, isLast = false, reason = WakeReason.HOST, othersDue = true), heir.run.wake)
        assertEquals(listOf(juno), heir.rest.map { it.member })
        // A lead that passes or only reacts hands the lead on too (RoomAddressingTest).
        listOf(TurnOutcome.Stopped, TurnOutcome.Parked).forEach { outcome ->
            assertEquals(outcome.toString(), RoomLeadFirst.Next.Done, RoomLeadFirst.after(marianne, result(marianne, outcome), waiting, null))
        }
        assertEquals(RoomLeadFirst.Next.Done, RoomLeadFirst.after(marianne, null, waiting, null))
    }

    // ---- the To-line ----

    @Test
    fun `the to-line shows the real plan`() {
        val lead = RoomWavePlanner.audience(input("Where should we stay?", members = listOf(marianne, rex)), smartPick = true)
        assertEquals(marianne, lead.lead)
        assertEquals(listOf(marianne, rex), lead.answer)
        assertEquals(listOf(rex), lead.mayChimeIn)
        assertFalse(lead.blind)
        assertFalse("two members: no pick", lead.pickMayNarrow)

        assertFalse("lead first: no pick", RoomWavePlanner.audience(input("Where should we stay?"), smartPick = true).pickMayNarrow)
        assertTrue(RoomWavePlanner.audience(input("Where should we stay?", leadFirst = false), smartPick = true).pickMayNarrow)
        assertFalse(RoomWavePlanner.audience(input("Where should we stay?", leadFirst = false), smartPick = false).pickMayNarrow)

        val everyone = RoomWavePlanner.audience(input("@everyone vote"), smartPick = true)
        assertTrue(everyone.blind)
        assertNull(everyone.lead)
        assertEquals(roster, everyone.answer)

        assertTrue("thanks wakes nobody", RoomWavePlanner.audience(input("thanks!").copy(lastAgent = rex to "Done."), true).answer.isEmpty())
        val whisper = RoomWavePlanner.audience(input("psst").copy(whisperTo = juno), true)
        assertEquals(listOf(juno), whisper.answer)
        assertNull(whisper.lead)
    }

    // ---- small rules ----

    @Test
    fun `a chime-in is shaped like a hand-off and recorded as chime`() {
        assertEquals("chime", WakeReason.CHIME.wire)
        assertEquals(RoomMemberTurn.Kind.HOP, RoomRoundEngine.kindFor(WakeReason.CHIME))
    }

    @Test
    fun `lead first is on by default, also for a room saved before it existed`() {
        assertTrue(RoomConfig().leadFirst)
        assertTrue(RoomConfig.decode("{\"parallel\":true,\"smartPick\":true}").leadFirst)
        val off = RoomConfig(leadFirst = false)
        assertEquals(off, RoomConfig.decode(RoomConfig.encode(off)))
    }

    @Test
    fun `picking who answers is an active round`() {
        assertTrue(RoomPresence(phase = RoundPhase.PICKING).active)
        assertFalse(RoomPresence(phase = RoundPhase.ENDED).active)
        assertEquals(emptyList<Uuid>(), RoomPresence().upNext)
    }
}
