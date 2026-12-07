package me.rerere.rikkahub.room

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * Every room answers in turn: whoever he addressed (a hard rule or the router) answers first, then
 * the others one at a time, least recently spoken first, each having read what was said and free
 * to stay quiet. An @name or a swipe reply keeps the others out. These are the plan's and the
 * queue's rules, without a model.
 */
class RoomInTurnTest {

    private val sam = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001")
    private val dana = Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002")
    private val leonie = Uuid.parse("cccccccc-0000-0000-0000-000000000003")
    private val rex = Uuid.parse("dddddddd-0000-0000-0000-000000000004")
    private val members = listOf(sam, dana, leonie, rex)
    private val names = mapOf(sam to "Sam", dana to "Dana", leonie to "Leonie", rex to "Rex")

    private fun input(
        text: String,
        routed: RoomAddressing? = null,
        recent: List<Uuid> = emptyList(),
        voices: Map<Uuid, RoomVoice> = emptyMap(),
        replyTo: Uuid? = null,
        hearOut: Uuid? = null,
        capReached: Boolean = false,
    ) = WaveInput(
        text = text, members = members, hostId = sam, names = names, ownerName = "Elif",
        voiceOf = { voices[it] ?: RoomVoice.NORMAL },
        replyTo = replyTo, hearOut = hearOut, capReached = capReached, recentSpeakers = recent, addressing = routed,
    )

    private fun wakes(input: WaveInput) = (RoomInTurn.plan(input) as RoomTurnPlan.Turns).wakes

    private fun said(id: Uuid?, text: String) =
        UIMessage(role = if (id == null) MessageRole.USER else MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text(text)), speakerId = id)

    // ---- the order ----

    @Test
    fun `the others answer least recently spoken first, one who never spoke before all`() {
        // Rex spoke last, Dana before him; Leonie never spoke.
        val order = wakes(input("what now?", routed = RoomRouter.EVERYONE_MAY_ANSWER, recent = listOf(rex, sam, dana)))
        assertEquals(listOf(sam, leonie, dana, rex), order.map { it.member })
        assertEquals("the host answers first", WakeReason.HOST, order.first().reason)
        assertEquals(listOf(sam, dana, rex), RoomInTurn.order(listOf(sam, dana, rex), emptyList()))
    }

    @Test
    fun `who spoke when is read from the room, a pass marker and his own lines aside`() {
        val messages = listOf(said(null, "hi"), said(dana, "hey"), said(rex, "yo"), RoomPass.marker(leonie), said(null, "so?"))
        assertEquals(listOf(rex, dana), RoomInTurn.recentSpeakers(messages, sam))
        val untagged = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("hello")))
        assertEquals("an untagged reply is the host's", listOf(sam), RoomInTurn.recentSpeakers(listOf(untagged), sam))
    }

    // ---- who answers ----

    @Test
    fun `the router's member answers first, then every other voiced member may add theirs`() {
        val order = wakes(input("haha really?", routed = RoomAddressing(named = listOf(leonie)), voices = mapOf(rex to RoomVoice.NAMED_ONLY)))
        assertEquals(listOf(leonie, sam, dana), order.map { it.member })
        assertEquals(WakeReason.MENTIONED, order.first().reason)
        assertTrue(order.drop(1).all { it.reason == WakeReason.CHIME && it.addressedBy == leonie })
    }

    @Test
    fun `an explicit @name or a swipe reply wakes only that member`() {
        assertEquals(listOf(RoomWake(leonie, isLast = false, reason = WakeReason.MENTIONED)), wakes(input("@Leonie and the tickets?")))
        assertEquals(
            listOf(RoomWake(rex, isLast = false, reason = WakeReason.REPLY)),
            wakes(input("which one did you book?", replyTo = rex)),
        )
        assertEquals(
            "a reply that also @names someone",
            listOf(rex, dana),
            wakes(input("@Dana what do you say?", replyTo = rex)).map { it.member },
        )
    }

    @Test
    fun `over the daily cap the host answers alone`() {
        val alone = wakes(input("where now?", capReached = true))
        assertEquals(listOf(RoomWake(sam, isLast = false, reason = WakeReason.HOST)), alone)
        assertTrue("with nobody else due it may not stay quiet", !alone.single().passOffered)
        assertEquals("a named member answers alone", listOf(leonie), wakes(input("@Leonie @Rex which train?", capReached = true)).map { it.member })
        assertEquals("only Rex's case, nobody answers it", listOf(rex), wakes(input("Hear Rex out", hearOut = rex, capReached = true)).map { it.member })
    }

    @Test
    fun `Hear X out - X makes the case first, then each other member answers it once`() {
        val heard = wakes(input("Hear Rex out", hearOut = rex, recent = listOf(dana)))
        assertEquals(RoomWake(rex, isLast = false, reason = WakeReason.HEAR_OUT), heard.first())
        assertEquals(listOf(sam, leonie, dana), heard.drop(1).map { it.member })
        assertTrue(heard.drop(1).all { it.reason == WakeReason.HEAR_OUT_REPLY && it.addressedBy == rex })
    }

    @Test
    fun `everyone and a vote stay blind, the others read what was said`() {
        val vote = wakes(input("Decide: Lisbon or Porto?"))
        assertEquals(members, vote.map { it.member })
        assertTrue(vote.all { it.reason == WakeReason.EVERYONE })
        vote.forEachIndexed { index, wake -> assertEquals(RoomMemberTurn.Kind.WAVE, RoomInTurn.kindOf(wake, first = index == 0)) }
        val chime = RoomWake(dana, isLast = false, reason = WakeReason.CHIME)
        assertEquals(RoomMemberTurn.Kind.HOP, RoomInTurn.kindOf(chime, first = false))
        val named = RoomWake(dana, isLast = false, reason = WakeReason.MENTIONED)
        assertEquals("the second one named reads the first answer", RoomMemberTurn.Kind.HOP, RoomInTurn.kindOf(named, first = false))
        assertEquals("the first answers on its own", RoomMemberTurn.Kind.WAVE, RoomInTurn.kindOf(named, first = true))
    }

    // ---- one at a time ----

    private fun waiting(wake: RoomWake) = RoomRoundEngine.MemberRun(wake, kind = RoomInTurn.kindOf(wake, first = false))

    private fun result(member: Uuid, reason: WakeReason, outcome: TurnOutcome, messageId: Uuid? = null) =
        MemberTurnResult(member, RoomWake(member, isLast = false, reason = reason), outcome, messageId = messageId)

    @Test
    fun `each next member has read the first answer, and its quick agreement lands on it`() {
        val answer = Uuid.random()
        val queue = RoomTurnQueue(
            listOf(
                waiting(RoomWake(dana, isLast = false, reason = WakeReason.CHIME, addressedBy = sam)),
                waiting(RoomWake(leonie, isLast = false, reason = WakeReason.CHIME, addressedBy = sam)),
            ),
        )
        val first = listOf(result(sam, WakeReason.HOST, TurnOutcome.Spoke, answer))
        val next = queue.next(first)!!
        assertEquals(dana, next.wake.member)
        assertEquals(WakeReason.CHIME, next.wake.reason)
        assertEquals(sam, next.wake.addressedBy)
        assertEquals(answer, next.hopSource)
        assertEquals(listOf(leonie), queue.remaining)
        val last = queue.next(first + result(dana, WakeReason.CHIME, TurnOutcome.Passed))!!
        assertEquals(leonie, last.wake.member)
        assertNull("nobody left", queue.next(first))
    }

    @Test
    fun `a first member who stays quiet, reacts or fails hands the first answer on`() {
        listOf(TurnOutcome.Passed, TurnOutcome.Reacted, TurnOutcome.Failed(null)).forEach { outcome ->
            val queue = RoomTurnQueue(
                listOf(
                    waiting(RoomWake(dana, isLast = false, reason = WakeReason.CHIME, addressedBy = sam)),
                    waiting(RoomWake(leonie, isLast = false, reason = WakeReason.CHIME, addressedBy = sam)),
                ),
            )
            val quiet = listOf(result(sam, WakeReason.HOST, outcome))
            assertEquals(
                outcome.toString(),
                RoomWake(dana, isLast = false, reason = WakeReason.HOST, othersDue = true),
                queue.next(quiet)!!.wake,
            )
            assertEquals(
                "the last one with nobody after it must answer",
                RoomWake(leonie, isLast = false, reason = WakeReason.HOST, othersDue = false),
                queue.next(quiet + result(dana, WakeReason.HOST, TurnOutcome.Passed))!!.wake,
            )
        }
    }

    @Test
    fun `a member he named keeps its own turn when the first stays quiet`() {
        val queue = RoomTurnQueue(listOf(waiting(RoomWake(dana, isLast = false, reason = WakeReason.MENTIONED))))
        assertEquals(WakeReason.MENTIONED, queue.next(listOf(result(leonie, WakeReason.MENTIONED, TurnOutcome.Passed)))!!.wake.reason)
    }

    @Test
    fun `a stopped or parked member, or a dissenter who will not make the case, ends it`() {
        fun danaWaits() = RoomTurnQueue(listOf(waiting(RoomWake(dana, isLast = false, reason = WakeReason.CHIME, addressedBy = sam))))
        listOf(TurnOutcome.Stopped, TurnOutcome.Parked).forEach { outcome ->
            val queue = danaWaits()
            assertNull(outcome.toString(), queue.next(listOf(result(sam, WakeReason.HOST, outcome))))
            assertTrue("nobody else is left", queue.remaining.isEmpty())
        }
        val hearing = RoomTurnQueue(listOf(waiting(RoomWake(dana, isLast = false, reason = WakeReason.HEAR_OUT_REPLY, addressedBy = rex))))
        assertNull(hearing.next(listOf(result(rex, WakeReason.HEAR_OUT, TurnOutcome.Passed))))
    }

    @Test
    fun `an answer to X's case lands a quick agreement on that case`() {
        val case = Uuid.random()
        val hearing = RoomTurnQueue(listOf(waiting(RoomWake(dana, isLast = false, reason = WakeReason.HEAR_OUT_REPLY, addressedBy = rex))))
        val next = hearing.next(listOf(result(rex, WakeReason.HEAR_OUT, TurnOutcome.Spoke, case)))!!
        assertEquals(WakeReason.HEAR_OUT_REPLY, next.wake.reason)
        assertEquals(case, next.hopSource)
    }

    @Test
    fun `a member asked by name answers next, as asked, ahead of the others`() {
        val answer = Uuid.random()
        val queue = RoomTurnQueue(
            listOf(
                waiting(RoomWake(dana, isLast = false, reason = WakeReason.CHIME, addressedBy = sam)),
                waiting(RoomWake(leonie, isLast = false, reason = WakeReason.CHIME, addressedBy = sam)),
            ),
        )
        val asked = HopDetection.Hop(leonie, "Leonie, you were there?")
        val next = queue.next(listOf(result(sam, WakeReason.HOST, TurnOutcome.Spoke, answer)), asked, hopsLeft = 2)!!
        assertEquals(RoomWake(leonie, isLast = false, reason = WakeReason.ADDRESSED, addressedBy = sam), next.wake)
        assertEquals("Leonie, you were there?", next.request)
        assertEquals(answer, next.hopSource)
        assertEquals(2, next.hopsLeft)
        assertEquals(RoomMemberTurn.Kind.HOP, next.kind)
        assertEquals("Dana still has her turn", listOf(dana), queue.remaining)
    }

    @Test
    fun `a blind vote never jumps the line for a member asked by name`() {
        val queue = RoomTurnQueue(listOf(RoomRoundEngine.MemberRun(RoomWake(dana, isLast = false, reason = WakeReason.EVERYONE))))
        val next = queue.next(listOf(result(sam, WakeReason.EVERYONE, TurnOutcome.Spoke, Uuid.random())), HopDetection.Hop(dana, "Dana?"))!!
        assertEquals(WakeReason.EVERYONE, next.wake.reason)
    }

    @Test
    fun `a hello nobody has answered gets an answer from the last one`() {
        val wave = RoomWake(dana, isLast = false, reason = WakeReason.WAVE, greeting = true)
        val next = RoomTurnQueue(listOf(waiting(wave))).next(listOf(result(sam, WakeReason.WAVE, TurnOutcome.Passed)))!!
        assertEquals(RoomWake(dana, isLast = false, reason = WakeReason.HOST, greeting = true), next.wake)
        val answered = RoomTurnQueue(listOf(waiting(wave))).next(listOf(result(sam, WakeReason.WAVE, TurnOutcome.Spoke, Uuid.random())))!!
        assertEquals("someone said hello back: the last may still stay quiet", wave, answered.wake)
    }

    @Test
    fun `a member asked by name never goes ahead of one he named himself`() {
        val queue = RoomTurnQueue(
            listOf(
                waiting(RoomWake(dana, isLast = false, reason = WakeReason.MENTIONED)),
                waiting(RoomWake(leonie, isLast = false, reason = WakeReason.CHIME, addressedBy = sam)),
            ),
        )
        val next = queue.next(listOf(result(sam, WakeReason.MENTIONED, TurnOutcome.Spoke, Uuid.random())), HopDetection.Hop(leonie, "Leonie, you?"))!!
        assertEquals(RoomWake(dana, isLast = false, reason = WakeReason.MENTIONED), next.wake)
        assertEquals(listOf(leonie), queue.remaining)
    }
}
