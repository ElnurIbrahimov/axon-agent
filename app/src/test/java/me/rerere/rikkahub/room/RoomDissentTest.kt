package me.rerere.rikkahub.room

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.Reaction
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.withReaction
import me.rerere.rikkahub.ui.components.room.RoomThread
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * C1 - the lone dissent spotlight: when exactly one member disagrees and at least two others agree
 * or answer without disputing, its reply never folds, it is marked "dissents", and the closing
 * line offers "Hear X out": X makes its case in full, then each other member answers it in a line.
 */
class RoomDissentTest {

    private val axon = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001")
    private val rex = Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002")
    private val juno = Uuid.parse("cccccccc-0000-0000-0000-000000000003")
    private val vera = Uuid.parse("dddddddd-0000-0000-0000-000000000004")
    private val names = mapOf(axon to "Axon", rex to "Rex", juno to "Juno", vera to "Vera")

    private fun owner(text: String, tag: UIMessageAnnotation.RoomTurn? = null) =
        UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text(text)), annotations = listOfNotNull(tag))

    private fun said(member: Uuid, text: String, reason: String, stance: String? = null, addressedBy: Uuid? = null) = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(UIMessagePart.Text(text)),
        speakerId = member,
        annotations = listOf(
            UIMessageAnnotation.RoomTurn(reason = reason, addressedBy = addressedBy?.toString(), stance = stance, gist = stance?.let { text }),
        ),
    )

    private fun UIMessage.thumbsUp(from: Uuid) =
        copy(annotations = annotations.withReaction(Reaction(RoomCommit.AGREE_EMOJI, from.toString(), kind = "react")))

    private fun standing(anchor: UIMessage, disputed: String) =
        RoomStanding(agreed = "Stay in Lisbon", disputed = disputed, anchorId = anchor.id.toString())

    private fun lone(anchor: UIMessage, round: List<UIMessage>, standing: RoomStanding? = null) =
        RoomDissent.of(anchor, round, hostId = axon, standing = standing, names = names)

    // ---- who dissents alone ----

    @Test
    fun `one push back against a host two agree with is a lone dissent`() {
        val ask = owner("Where should we stay in Lisbon?")
        val lead = said(axon, "The Memmo Alfama.", "host").thumbsUp(juno)
        val pushBack = said(rex, "The Alfama is loud at night; Chiado.", "chime", stance = RoomDissent.PUSH_BACK)
        val comeback = said(axon, "Fair point, Rex — but it has double glazing.", "comeback", addressedBy = rex)
        assertEquals(RoomDissent.Lone(rex, pushBack.id), lone(ask, listOf(lead, pushBack, comeback)))
    }

    @Test
    fun `two who push back are not a lone dissent, nor is nobody`() {
        val ask = owner("Where should we stay in Lisbon?")
        val lead = said(axon, "The Memmo Alfama.", "host").thumbsUp(vera)
        val rexBack = said(rex, "Too loud.", "chime", stance = RoomDissent.PUSH_BACK)
        val junoBack = said(juno, "Too dear in June.", "chime", stance = RoomDissent.PUSH_BACK)
        assertNull(lone(ask, listOf(lead, rexBack, junoBack)))

        val add = said(juno, "Book by May.", "chime", stance = RoomDissent.ADD)
        assertNull(lone(ask, listOf(lead, add)))
    }

    @Test
    fun `a dissent needs two others who agree or answered`() {
        val ask = owner("Where should we stay in Lisbon?")
        val lead = said(axon, "The Memmo Alfama.", "host")
        val pushBack = said(rex, "Too loud.", "chime", stance = RoomDissent.PUSH_BACK)
        assertNull("only the host besides it", lone(ask, listOf(lead, pushBack)))

        val add = said(juno, "Book by May.", "chime", stance = RoomDissent.ADD)
        assertEquals("the host and one who answered without disputing", RoomDissent.Lone(rex, pushBack.id), lone(ask, listOf(lead, pushBack, add)))
    }

    @Test
    fun `a host that concedes with a thumbs-up ends the dissent`() {
        val ask = owner("Where should we stay in Lisbon?")
        val lead = said(axon, "The Memmo Alfama.", "host").thumbsUp(juno)
        val pushBack = said(rex, "Too loud.", "chime", stance = RoomDissent.PUSH_BACK).thumbsUp(axon)
        assertNull(lone(ask, listOf(lead, pushBack)))
    }

    @Test
    fun `the standing card naming one member alone marks its dissent`() {
        val ask = owner("Launch now or wait?")
        val lead = said(axon, "Launch now.", "host")
        val junoSays = said(juno, "Launch, and watch churn.", "chime")
        val veraSays = said(vera, "Wait for the Q2 data.", "chime")
        val round = listOf(lead, junoSays, veraSays)
        assertEquals(RoomDissent.Lone(vera, veraSays.id), lone(ask, round, standing(ask, "Vera: wait for Q2 data")))
        // In Chinese text a Latin name sits right against the next character.
        assertEquals(RoomDissent.Lone(vera, veraSays.id), lone(ask, round, standing(ask, "Vera认为要等第二季度数据")))

        assertNull("two named: not alone", lone(ask, round, standing(ask, "Vera wants Q2 data, Juno does not")))
        assertNull("no real dispute", lone(ask, round, standing(ask, "none")))
        assertNull("another round's card", lone(ask, round, standing(owner("Earlier"), "Vera: wait")))
    }

    @Test
    fun `when anyone pushed back, the push backs alone decide and the card is not read`() {
        val ask = owner("Launch now or wait?")
        val lead = said(axon, "Launch now.", "host").thumbsUp(juno)
        val pushBack = said(rex, "Wait a week.", "chime", stance = RoomDissent.PUSH_BACK)
        val veraSays = said(vera, "Q2 first.", "chime")
        val round = listOf(lead, pushBack, veraSays)
        assertEquals(RoomDissent.Lone(rex, pushBack.id), lone(ask, round, standing(ask, "Vera: wait for Q2")))
        assertEquals(RoomDissent.Lone(rex, pushBack.id), lone(ask, round, standing(ask, "Rex: wait a week")))
    }

    @Test
    fun `the card never makes the round's lead or a member that only added a dissenter`() {
        val ask = owner("Launch now or wait?")
        val lead = said(axon, "Launch now.", "host")
        val junoAdds = said(juno, "Launch, and watch churn.", "chime", stance = RoomDissent.ADD)
        val veraSays = said(vera, "Launch.", "chime")
        val round = listOf(lead, junoAdds, veraSays)
        assertNull("the host it names", lone(ask, round, standing(ask, "Axon: launch now regardless")))
        assertNull("a member whose line only added", lone(ask, round, standing(ask, "Juno: watch churn first")))
        // A lead he named is not the host, and is still the lead.
        val named = said(rex, "Launch now.", "named")
        assertNull(lone(ask, listOf(named, said(juno, "Yes.", "chime"), said(vera, "Yes.", "chime")), standing(ask, "Rex: launch now")))
    }

    @Test
    fun `everyone at once has no detector`() {
        val ask = owner("@everyone launch now or wait?")
        val round = listOf(
            said(axon, "Launch.", "everyone"),
            said(juno, "Launch.", "everyone"),
            said(vera, "Wait for Q2.", "everyone"),
        )
        assertNull(lone(ask, round, standing(ask, "Vera: wait for Q2")))
        val wave = round.map { m -> m.copy(annotations = listOf(UIMessageAnnotation.RoomTurn(reason = "wave"))) }
        assertNull(lone(ask, wave, standing(ask, "Vera: wait for Q2")))
    }

    @Test
    fun `every round keeps its own dissent mark`() {
        val first = owner("Where should we stay?")
        val lead = said(axon, "The Memmo.", "host").thumbsUp(juno)
        val pushBack = said(rex, "Too loud.", "chime", stance = RoomDissent.PUSH_BACK)
        val second = owner("And dinner?")
        val dinner = said(axon, "Taberna da Rua.", "host").thumbsUp(juno).thumbsUp(rex)
        val marks = RoomDissent.marks(listOf(first, lead, pushBack, second, dinner), axon, standing = null, names = names)
        assertEquals(mapOf(pushBack.id to rex), marks)
    }

    @Test
    fun `the closing line offers to hear the dissenter out, once`() {
        val ask = owner("Where should we stay in Lisbon?")
        val lead = said(axon, "The Memmo Alfama.", "host").thumbsUp(juno)
        val pushBack = said(rex, "Too loud.", "chime", stance = RoomDissent.PUSH_BACK)
        val record = RoomRoundRecord(anchorId = ask.id.toString(), workedMs = 20_000)
        val summary = RoomRoundSummary.of(record, listOf(ask, lead, pushBack), axon, standing = null, names = names)!!
        assertEquals(rex, summary.dissenter)
        assertTrue(summary.chips(disagreement = false).contains(RoomClosingChip.HEAR_OUT))

        // The round that heard Rex out: Rex leads it, so the card cannot mark him again, nor offer it.
        val hear = owner("Hear Rex out", RoomProjection.ownerTag(replyTo = rex, whisper = false, hearOut = true))
        val case = said(rex, "Chiado is quieter and as central.", "hear_out")
        val axonLine = said(axon, "Still the Memmo.", "hear_out_reply", addressedBy = rex)
        val junoLine = said(juno, "The Memmo.", "hear_out_reply", addressedBy = rex)
        val after = RoomRoundSummary.of(
            RoomRoundRecord(anchorId = hear.id.toString()),
            listOf(ask, lead, pushBack, hear, case, axonLine, junoLine),
            axon,
            standing = standing(hear, "Rex still says Chiado"),
            names = names,
        )!!
        assertNull(after.dissenter)
        assertFalse(after.chips(disagreement = true).contains(RoomClosingChip.HEAR_OUT))
    }

    @Test
    fun `a dissenter who has left the room is not offered`() {
        val ask = owner("Where should we stay in Lisbon?")
        val lead = said(axon, "The Memmo Alfama.", "host").thumbsUp(juno)
        val pushBack = said(rex, "Too loud.", "chime", stance = RoomDissent.PUSH_BACK)
        val summary = RoomRoundSummary.of(RoomRoundRecord(anchorId = ask.id.toString()), listOf(ask, lead, pushBack), axon)!!
        assertTrue(summary.chips(disagreement = false, members = listOf(axon, rex, juno)).contains(RoomClosingChip.HEAR_OUT))
        assertFalse(summary.chips(disagreement = false, members = listOf(axon, juno)).contains(RoomClosingChip.HEAR_OUT))
    }

    @Test
    fun `no dissent, no chip`() {
        val ask = owner("Gabala or Sheki?")
        val lead = said(axon, "Gabala.", "host").thumbsUp(juno).thumbsUp(rex)
        val summary = RoomRoundSummary.of(RoomRoundRecord(anchorId = ask.id.toString()), listOf(ask, lead), axon)!!
        assertNull(summary.dissenter)
        assertFalse(summary.chips(disagreement = true).contains(RoomClosingChip.HEAR_OUT))
    }

    // ---- it never folds ----

    @Test
    fun `a push back is never folded as a near-copy`() {
        val earlier = CommittedReply(axon, Uuid.random(), "Gabala is closer and cheaper than Sheki.")
        fun decide(mayFold: Boolean) = RoomCommit.decide(
            text = "Gabala is closer and cheaper than Sheki.",
            usedTools = false,
            wake = RoomWake(rex, isLast = false, reason = WakeReason.ADDRESSED),
            selfName = "Rex",
            names = names,
            committed = listOf(earlier),
            mayFold = mayFold,
        )
        assertEquals(CommitDecision.Duplicate(earlier.messageId), decide(mayFold = true))
        assertEquals(CommitDecision.Post, decide(mayFold = false))
    }

    @Test
    fun `a dissent inside long side talk stays out of the fold`() {
        val talk = List(5) { i -> said(listOf(rex, juno)[i % 2], "Point $i", "handoff", addressedBy = listOf(juno, rex)[i % 2]) }
        val open = RoomThread.decorate(talk, liveFrom = Int.MAX_VALUE, liveIds = emptySet(), opened = emptySet())
        assertTrue("five fold", open[2].folded)
        val kept = RoomThread.decorate(talk, liveFrom = Int.MAX_VALUE, liveIds = emptySet(), opened = emptySet(), keep = setOf(talk[2].id))
        assertFalse(kept[2].folded)
        assertTrue("the rest of the run still folds", kept[1].folded)
    }

    @Test
    fun `the read's push back rides its turn, and its reply records stance and line`() {
        val leadMessage = Uuid.random()
        val waiting = listOf(
            RoomWake(rex, isLast = false, reason = WakeReason.CHIME, addressedBy = axon),
            RoomWake(juno, isLast = false, reason = WakeReason.CHIME, addressedBy = axon),
        )
        val next = RoomLeadFirst.after(
            lead = axon,
            result = MemberTurnResult(axon, RoomWake(axon, isLast = false, reason = WakeReason.HOST), TurnOutcome.Spoke, leadMessage, "The Memmo."),
            waiting = waiting,
            lines = mapOf(rex to "Too loud at night", juno to "Book by May"),
            pushBacks = setOf(rex),
        ) as RoomLeadFirst.Next.Chime
        assertEquals(mapOf(rex to RoomDissent.PUSH_BACK, juno to RoomDissent.ADD), next.runs.associate { it.wake.member to it.stance })

        val reply = said(rex, "The Alfama is loud at night.", "chime")
        val turn = RoomDissent.stamped(reply, RoomDissent.PUSH_BACK, "Too loud at night")
            .annotations.filterIsInstance<UIMessageAnnotation.RoomTurn>().single()
        assertEquals("chime", turn.reason)
        assertEquals(RoomDissent.PUSH_BACK, turn.stance)
        assertEquals("Too loud at night", turn.gist)
        assertEquals(RoomDissent.PUSH_BACK, RoomDissent.stanceOf(RoomDissent.stamped(reply, RoomDissent.PUSH_BACK, "x")))
        assertEquals("no stance, no change", reply, RoomDissent.stamped(reply, null, null))
    }

    // ---- persisted, and old rows still read ----

    @Test
    fun `a reply saved before stance existed decodes, and a new one keeps it`() {
        val old = """{"id":"${Uuid.random()}","role":"assistant","parts":[{"type":"text","text":"Too loud."}],""" +
            """"annotations":[{"type":"room_turn","reason":"chime","addressedBy":"$axon"}],"speakerId":"$rex"}"""
        val turn = JsonInstant.decodeFromString<UIMessage>(old).annotations.filterIsInstance<UIMessageAnnotation.RoomTurn>().single()
        assertEquals("chime", turn.reason)
        assertNull(turn.stance)
        assertNull(turn.gist)
        assertNull(turn.blind)

        val stamped = RoomDissent.stamped(said(rex, "Too loud.", "chime"), RoomDissent.PUSH_BACK, "Too loud")
        val back = JsonInstant.decodeFromString<UIMessage>(JsonInstant.encodeToString(UIMessage.serializer(), stamped))
        assertEquals(RoomDissent.PUSH_BACK, RoomDissent.stanceOf(back))
        val fold = UIMessageAnnotation.RoomTurn(reason = "duplicate", target = "x", blind = true)
        val folded = said(rex, "Same.", "chime").copy(annotations = listOf(fold))
        assertEquals(
            true,
            JsonInstant.decodeFromString<UIMessage>(JsonInstant.encodeToString(UIMessage.serializer(), folded))
                .annotations.filterIsInstance<UIMessageAnnotation.RoomTurn>().single().blind,
        )
    }

    // ---- Hear X out ----

    private fun plan(capReached: Boolean = false, leadFirst: Boolean = true) = RoomWavePlanner.plan(
        WaveInput(
            text = "Hear Vera out",
            members = listOf(axon, rex, juno, vera),
            hostId = axon,
            names = names,
            ownerName = "Sam",
            hearOut = vera,
            capReached = capReached,
            leadFirst = leadFirst,
        ),
    ) as WavePlan.Wake

    @Test
    fun `hearing Vera out wakes her first in full, then each other member for one line`() {
        val plan = plan()
        assertEquals(listOf(RoomWake(vera, isLast = false, reason = WakeReason.HEAR_OUT)), plan.wakes)
        assertEquals(
            listOf(axon, rex, juno).map { RoomWake(it, isLast = false, reason = WakeReason.HEAR_OUT_REPLY, addressedBy = vera) },
            plan.chimes,
        )
        assertEquals(RoomReplyLength.FULL, RoomReplyLength.of(WakeReason.HEAR_OUT))
        assertEquals(RoomReplyLength.SIDE, RoomReplyLength.of(WakeReason.HEAR_OUT_REPLY))
        assertEquals("the same in a room that answers all at once", plan, plan(leadFirst = false))
        assertEquals("over today's budget she alone answers", emptyList<RoomWake>(), plan(capReached = true).chimes)

        // Once she has made her case, every other member reads it and answers; no call decides who.
        val case = Uuid.random()
        val result = MemberTurnResult(vera, plan.wakes.single(), TurnOutcome.Spoke, case, "Here is why.")
        assertFalse(RoomLeadFirst.readsAfter(reads = true, result = result, waiting = plan.chimes, lead = vera))
        val next = RoomLeadFirst.after(vera, result, plan.chimes, lines = null) as RoomLeadFirst.Next.Chime
        assertEquals(listOf(axon, rex, juno), next.runs.map { it.wake.member })
        assertTrue(next.runs.all { it.kind == RoomMemberTurn.Kind.HOP && it.hopSource == case && it.wake.addressedBy == vera })
    }

    @Test
    fun `if her case fails nobody else makes it for her`() {
        val plan = plan()
        val failed = MemberTurnResult(vera, plan.wakes.single(), TurnOutcome.Failed(IllegalStateException("model down")))
        assertEquals(RoomLeadFirst.Next.Done, RoomLeadFirst.after(vera, failed, plan.chimes, lines = null))
        // Any other failed lead still hands over.
        val host = MemberTurnResult(axon, RoomWake(axon, isLast = false, reason = WakeReason.HOST), TurnOutcome.Failed(IllegalStateException("x")))
        val waiting = listOf(RoomWake(rex, isLast = false, reason = WakeReason.CHIME, addressedBy = axon))
        assertTrue(RoomLeadFirst.after(axon, host, waiting, lines = null) is RoomLeadFirst.Next.NewLead)
    }

    @Test
    fun `her case and their answers hand nothing on`() {
        listOf(WakeReason.HEAR_OUT, WakeReason.HEAR_OUT_REPLY).forEach { reason ->
            val result = MemberTurnResult(rex, RoomWake(rex, isLast = false, reason = reason, addressedBy = vera), TurnOutcome.Spoke, Uuid.random(), "@Juno?")
            assertEquals(reason.name, HopDetection.None, RoomLeadFirst.handsOn(result, HopDetection.Hop(juno, "@Juno?"), lead = vera, pushBacks = emptySet()))
        }
    }

    @Test
    fun `the cues ask for her full case, and for one answer to it from the others`() {
        fun cue(reason: WakeReason, note: String? = null) = RoomPreamble.cue(
            RoomCue(reason = reason, ownerName = "Sam", leadName = "Axon", addressedByName = "Vera", note = note),
        )
        val case = cue(WakeReason.HEAR_OUT, note = "Wait for the Q2 data")
        assertTrue(case, case.contains("Sam wants to hear you out"))
        assertTrue(case, case.contains("\"Wait for the Q2 data\""))
        assertTrue(case, case.contains("Make your case in full"))
        assertTrue(case, case.contains("Do not PASS"))
        assertFalse(WakeReason.HEAR_OUT.offersPass)

        val answer = cue(WakeReason.HEAR_OUT_REPLY)
        assertTrue(answer, answer.contains("Vera made their case above"))
        assertTrue(answer, answer.contains("in one or two sentences"))
        assertTrue(answer, answer.contains("REACT 👍"))
        assertFalse(answer, answer.contains("PASS is allowed"))
        assertTrue("a stray PASS never posts as words", WakeReason.HEAR_OUT_REPLY.offersPass)
    }

    @Test
    fun `their answers are judged like a hand-off from her, and a thumbs-up lands on her case`() {
        val case = Uuid.random()
        val wake = RoomWake(rex, isLast = false, reason = WakeReason.HEAR_OUT_REPLY, addressedBy = vera)
        val decision = RoomCommit.decide(
            text = "REACT 👍",
            usedTools = false,
            wake = RoomCommit.judged(wake),
            selfName = "Rex",
            names = names,
            committed = emptyList(),
            hopSource = case,
        )
        assertEquals(CommitDecision.React(case, "👍", "react"), decision)
    }

    @Test
    fun `the new turns are recorded on the wire, and a build that does not know them reads full length`() {
        assertEquals("hear_out", WakeReason.HEAR_OUT.wire)
        assertEquals("hear_out_reply", WakeReason.HEAR_OUT_REPLY.wire)
        assertEquals(WakeReason.HEAR_OUT, wakeReasonOf("hear_out"))
        assertEquals(WakeReason.HEAR_OUT_REPLY, wakeReasonOf("hear_out_reply"))
        assertEquals(RoomReplyLength.FULL, RoomReplyLength.ofWire("some_future_turn"))
        // Regenerating her case makes it again; an answer to it is re-asked as one he named.
        assertEquals(WakeReason.HEAR_OUT, RoomWake.forRegenerate(vera, axon, RoomMode.OPEN_FLOOR, null, recorded = "hear_out").reason)
        assertFalse(RoomWake.forRegenerate(rex, axon, RoomMode.OPEN_FLOOR, null, recorded = "hear_out_reply").reason.offersPass)
    }

    @Test
    fun `the chip sends a plain message for her, tagged so the room hears her out`() {
        val tag = RoomProjection.ownerTag(replyTo = vera, whisper = false, hearOut = true)!!
        assertEquals(RoomProjection.HEAR_OUT_REASON, tag.reason)
        assertEquals(vera.toString(), tag.addressedBy)
        val message = owner("Hear Vera out", tag)
        assertEquals(vera, RoomProjection.hearOutFor(message))
        assertNull("not a whisper", RoomProjection.whisperFor(message, axon))

        assertEquals(RoomProjection.WHISPER_REASON, RoomProjection.ownerTag(vera, whisper = true, hearOut = true)!!.reason)
        assertEquals(RoomProjection.REPLY_REASON, RoomProjection.ownerTag(vera, whisper = false, hearOut = false)!!.reason)
        assertNull(RoomProjection.ownerTag(null, whisper = false, hearOut = true))
        assertNull(RoomProjection.hearOutFor(owner("Hi", RoomProjection.ownerTag(vera, whisper = false, hearOut = false))))
    }
}
