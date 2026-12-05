package me.rerere.rikkahub.room

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.Reaction
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.withReaction
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * C2 - the mind-change trail: a member's second turn on the same message ("react", "comeback",
 * "hear_out_reply") that begins "CHANGED: <earlier view>", or a 👍 that concedes, marks the reply
 * "X changed their mind · was: …"; one fast call, cached on the reply, says what moved it.
 */
class RoomMindChangeTest {

    private val axon = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001")
    private val rex = Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002")
    private val juno = Uuid.parse("cccccccc-0000-0000-0000-000000000003")
    private val vera = Uuid.parse("dddddddd-0000-0000-0000-000000000004")
    private val names = mapOf(axon to "Axon", rex to "Rex", juno to "Juno", vera to "Vera")

    private fun owner(text: String, tag: UIMessageAnnotation.RoomTurn? = null) =
        UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text(text)), annotations = listOfNotNull(tag))

    private fun said(
        member: Uuid,
        text: String,
        reason: String,
        stance: String? = null,
        gist: String? = stance?.let { text },
        addressedBy: Uuid? = null,
        changedFrom: String? = null,
    ) = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(UIMessagePart.Text(text)),
        speakerId = member,
        annotations = listOf(
            UIMessageAnnotation.RoomTurn(
                reason = reason,
                addressedBy = addressedBy?.toString(),
                stance = stance,
                gist = gist,
                changedFrom = changedFrom,
            ),
        ),
    )

    private fun UIMessage.thumbsUp(from: Uuid, kind: String = "react") =
        copy(annotations = annotations.withReaction(Reaction(RoomCommit.AGREE_EMOJI, from.toString(), kind = kind)))

    private fun hearOut(member: Uuid) = owner("Hear ${names[member]} out", RoomProjection.ownerTag(member, whisper = false, hearOut = true))

    // ---- the marker ----

    @Test
    fun `the marker opens the reply and gives the earlier view`() {
        assertEquals(
            RoomMindChange.Marker("wait for Q2 data", "Rex's churn numbers settle it: ship now."),
            RoomMindChange.parse("CHANGED: wait for Q2 data\nRex's churn numbers settle it: ship now."),
        )
        assertEquals("a sentence end", RoomMindChange.Marker("wait for Q2 data", "Ship now."), RoomMindChange.parse("CHANGED: wait for Q2 data. Ship now."))
        assertEquals("a dash", RoomMindChange.Marker("wait for Q2 data", "ship now."), RoomMindChange.parse("CHANGED: wait for Q2 data — ship now."))
        assertEquals("a comma when nothing else ends it", RoomMindChange.Marker("wait for Q2 data", "now I'd ship."), RoomMindChange.parse("CHANGED: wait for Q2 data, now I'd ship."))
        assertEquals("a decimal is not a sentence end", RoomMindChange.Marker("3.5% growth", "Now 4%."), RoomMindChange.parse("CHANGED: 3.5% growth\nNow 4%."))
    }

    @Test
    fun `bold, italics, a full-width colon and leading spaces are all a marker`() {
        val want = RoomMindChange.Marker("wait for Q2 data", "Ship now.")
        assertEquals(want, RoomMindChange.parse("**CHANGED:** wait for Q2 data\nShip now."))
        assertEquals(want, RoomMindChange.parse("**CHANGED**: wait for Q2 data\nShip now."))
        assertEquals(want, RoomMindChange.parse("**CHANGED: wait for Q2 data**\nShip now."))
        assertEquals(want, RoomMindChange.parse("*CHANGED:* wait for Q2 data. Ship now."))
        assertEquals(want, RoomMindChange.parse("_CHANGED_: \"wait for Q2 data\". Ship now."))
        assertEquals(want, RoomMindChange.parse("CHANGED：wait for Q2 data\nShip now."))
        assertEquals(want, RoomMindChange.parse("   \n  CHANGED: wait for Q2 data\nShip now."))
        assertEquals(
            "a Chinese reply",
            RoomMindChange.Marker("等第二季度数据", "Rex 的数据说服了我：现在就上线。"),
            RoomMindChange.parse("CHANGED：等第二季度数据。Rex 的数据说服了我：现在就上线。"),
        )
        assertEquals("the answer's own bold stays", RoomMindChange.Marker("wait", "**Ship now.** Churn is low."), RoomMindChange.parse("CHANGED: wait\n**Ship now.** Churn is low."))
    }

    @Test
    fun `no marker, or one not at the start, is not a marker`() {
        assertNull(RoomMindChange.parse("Ship now: churn is low."))
        assertNull(RoomMindChange.parse("Fair point, Rex. CHANGED: wait for Q2 data."))
        assertNull(RoomMindChange.parse("I have CHANGED: my view."))
        assertNull(RoomMindChange.parse("CHANGED my mind: ship now."))
        assertNull(RoomMindChange.parse(""))
    }

    @Test
    fun `only CHANGED in capitals is a marker`() {
        assertNull(RoomMindChange.parse("Changed: the endpoint moved to /v2."))
        assertNull(RoomMindChange.parse("changed: wait for Q2 data\nShip now."))
        assertEquals("Changed: the endpoint moved to /v2.", RoomMindChange.withoutMarker("Changed: the endpoint moved to /v2."))
        assertEquals("Changed: x", RoomMindChange.answer(WakeReason.COMEBACK, "Changed: x"))
    }

    @Test
    fun `the speaker's own leaked label in front of the marker does not hide it`() {
        val want = RoomMindChange.Marker("wait for Q2 data", "Ship now.")
        assertEquals(want, RoomMindChange.parse("Vera: CHANGED: wait for Q2 data\nShip now.", selfName = "Vera"))
        assertEquals(want, RoomMindChange.parse("[Vera] CHANGED: wait for Q2 data\nShip now.", selfName = "Vera"))
        assertEquals(want, RoomMindChange.parse("**Vera:** CHANGED: wait for Q2 data\nShip now.", selfName = "Vera"))
        assertNull("another member's label is not hers", RoomMindChange.parse("Rex: CHANGED: wait for Q2 data\nShip now.", selfName = "Vera"))
        assertEquals("Ship now.", RoomMindChange.withoutMarker("Vera: CHANGED: wait for Q2 data\nShip now.", selfName = "Vera"))
        assertEquals("Ship now.", RoomMindChange.answer(WakeReason.REACT, "[Vera] CHANGED: wait for Q2 data\nShip now.", selfName = "Vera"))
        assertEquals("no marker: the label stays for the usual paths", "Vera: Ship now.", RoomMindChange.withoutMarker("Vera: Ship now.", selfName = "Vera"))
        val labelled = said(vera, "Vera: CHANGED: wait for Q2 data\nShip now.", "react")
        val stored = RoomMindChange.stamped(labelled, RoomMindChange.parse(labelled.toText(), selfName = "Vera"), selfName = "Vera")
        assertEquals("Ship now.", stored.toText())
        assertEquals("wait for Q2 data", stored.annotations.filterIsInstance<UIMessageAnnotation.RoomTurn>().single().changedFrom)
    }

    @Test
    fun `while a reply streams only a line break or a sentence end ends the view, so the bubble stays steady`() {
        // The comma is read only once the turn settles.
        listOf("CHANGED: wait for Q2 data, now", "CHANGED: wait for Q2 data, now I'd", "CHANGED: wait for Q2 data, now I'd ship").forEach {
            assertEquals(it, "", RoomMindChange.withoutMarker(it))
        }
        assertEquals("Because Rex", RoomMindChange.withoutMarker("CHANGED: wait for Q2 data, now I'd ship. Because Rex"))
        assertEquals(RoomMindChange.Marker("wait for Q2 data", "now I'd ship"), RoomMindChange.parse("CHANGED: wait for Q2 data, now I'd ship"))
        assertEquals(
            RoomMindChange.Marker("wait for Q2 data, now I'd ship", ""),
            RoomMindChange.parse("CHANGED: wait for Q2 data, now I'd ship", settled = false),
        )
    }

    @Test
    fun `a reply that is only its marker - a comeback or a hearing answer concedes with a thumbs-up, a react reply posts its view`() {
        listOf("CHANGED: from the Memmo Alfama to Chiado.", "CHANGED: I now agree with Rex.").forEach { raw ->
            assertEquals(raw, RoomMindChange.Read(RoomCommit.AGREE_EMOJI, RoomMindChange.parse(raw), viewOnly = false), RoomMindChange.read(WakeReason.COMEBACK, raw))
            assertEquals(raw, RoomCommit.AGREE_EMOJI, RoomMindChange.read(WakeReason.HEAR_OUT_REPLY, raw).text)
        }
        val react = RoomMindChange.read(WakeReason.REACT, "CHANGED: I now agree with Rex.")
        assertEquals("I now agree with Rex.", react.text)
        assertTrue(react.viewOnly)
        assertEquals("words after it are judged as they are", "Ship now.", RoomMindChange.read(WakeReason.COMEBACK, "CHANGED: wait\nShip now.").text)
        assertEquals("no marker, the text as it is", RoomMindChange.Read("Ship now.", null), RoomMindChange.read(WakeReason.REACT, "Ship now."))

        // The comeback's 👍 lands on the push back (its hand-off source), so the host's answer is marked.
        val ask = owner("Where should we stay in Lisbon?")
        val lead = said(axon, "The Memmo Alfama. It has a terrace.", "host")
        val pushBack = said(rex, "The Alfama is loud at night; Chiado.", "chime", stance = RoomDissent.PUSH_BACK)
        val decided = RoomCommit.decide(
            text = RoomMindChange.read(WakeReason.COMEBACK, "CHANGED: from the Memmo Alfama to Chiado.").text,
            usedTools = false,
            wake = RoomCommit.judged(RoomWake(axon, isLast = false, reason = WakeReason.COMEBACK, addressedBy = rex)),
            selfName = "Axon",
            names = names,
            committed = emptyList(),
            hopSource = pushBack.id,
        )
        assertEquals(CommitDecision.React(pushBack.id, RoomCommit.AGREE_EMOJI, "react"), decided)
        val mark = RoomMindChange.marks(listOf(ask, lead, pushBack.thumbsUp(axon)), axon).values.single()
        assertEquals(lead.id, mark.messageId)
    }

    @Test
    fun `a react reply that is only its view posts it plainly, and the member's blind answer carries the mark`() {
        val raw = "CHANGED: I now agree with Rex."
        val read = RoomMindChange.read(WakeReason.REACT, raw, selfName = "Vera")
        val posted = RoomMindChange.stamped(said(vera, raw, "react"), read.marker, selfName = "Vera", viewOnly = true)
        assertEquals("I now agree with Rex.", posted.toText())
        assertNull("the posted view is not itself marked", posted.annotations.filterIsInstance<UIMessageAnnotation.RoomTurn>().single().changedFrom)

        val ask = owner("Launch now or wait?")
        val veraBlind = said(vera, "Wait for the Q2 data. Churn is unclear.", "wave")
        val rexBlind = said(rex, "Launch now: churn fell to 2% in October.", "wave")
        val messages = listOf(ask, veraBlind, rexBlind, posted)
        assertEquals("her first answer this round", veraBlind.id, RoomMindChange.firstAnswer(messages, ask.id, vera, axon)?.id)
        assertNull("none from a member that did not answer", RoomMindChange.firstAnswer(messages, ask.id, juno, axon))
        val stamped = messages.map { if (it.id == veraBlind.id) RoomMindChange.changedLater(it) else it }
        val mark = RoomMindChange.marks(stamped, axon).values.single()
        assertEquals(veraBlind.id, mark.messageId)
        assertEquals(vera, mark.member)
        assertEquals("Wait for the Q2 data.", mark.was)
        assertEquals(veraBlind.id, mark.firstId)
        assertEquals("its new answer is the posted view", posted.id, mark.newId)
    }

    @Test
    fun `a react reply that says CHANGED then reacts gives a thumbs-up, and its blind answer carries the mark`() {
        val ask = owner("Launch now or wait?")
        val veraBlind = RoomMindChange.changedLater(said(vera, "Wait for the Q2 data. Churn is unclear.", "wave"))
        val rexBlind = said(rex, "Launch now: churn fell to 2% in October.", "wave").thumbsUp(vera)
        assertEquals("REACT 👍", RoomMindChange.read(WakeReason.REACT, "CHANGED: wait for Q2 data\nREACT 👍").text)
        val mark = RoomMindChange.marks(listOf(ask, veraBlind, rexBlind), axon).values.single()
        assertEquals(veraBlind.id, mark.messageId)
        assertNull(mark.newId)
        assertEquals("what it agreed with", rexBlind.id, mark.agreedWith)
        val context = RoomMindChange.context(listOf(ask, veraBlind, rexBlind), axon, mark, names)!!
        assertEquals("Rex", context.agreedWith)
    }

    @Test
    fun `a react-round REACT is a reaction on the round's lead answer, not a bubble`() {
        val lead = Uuid.random()
        val wake = RoomWake(vera, isLast = false, reason = WakeReason.REACT)
        assertEquals(
            CommitDecision.React(lead, RoomCommit.AGREE_EMOJI, "react"),
            RoomCommit.decide("REACT 👍", usedTools = false, wake = RoomCommit.judged(wake), selfName = "Vera", names = names, committed = emptyList(), hopSource = lead),
        )
        assertEquals(
            CommitDecision.React(lead, RoomCommit.AGREE_EMOJI, "agree"),
            RoomCommit.decide("Agreed.", usedTools = false, wake = RoomCommit.judged(wake), selfName = "Vera", names = names, committed = emptyList(), hopSource = lead),
        )
        assertEquals(
            CommitDecision.Post,
            RoomCommit.decide("Rex's churn settles it: launch.", usedTools = false, wake = RoomCommit.judged(wake), selfName = "Vera", names = names, committed = emptyList(), hopSource = lead),
        )
        assertFalse(RoomCommit.speaks("REACT 👍", usedTools = false, wake = RoomCommit.judged(wake), selfName = "Vera", names = names))

        // The lead answer: the first answer of the wave on screen that is not the reactor's own.
        val veraAnswer = MemberTurnResult(vera, RoomWake(vera, isLast = false, reason = WakeReason.WAVE), TurnOutcome.Spoke, Uuid.random(), "x", firstVisibleAtMs = 10)
        val rexAnswer = MemberTurnResult(rex, RoomWake(rex, isLast = false, reason = WakeReason.WAVE), TurnOutcome.Spoke, Uuid.random(), "y", firstVisibleAtMs = 20)
        val junoPassed = MemberTurnResult(juno, RoomWake(juno, isLast = false, reason = WakeReason.WAVE), TurnOutcome.Passed, null, "", firstVisibleAtMs = 5)
        val results = listOf(rexAnswer, junoPassed, veraAnswer)
        assertEquals(veraAnswer.messageId, RoomRoundEngine.reactTarget(results, rex))
        assertEquals("its own answer is not its target", rexAnswer.messageId, RoomRoundEngine.reactTarget(results, vera))
        assertNull(RoomRoundEngine.reactTarget(listOf(veraAnswer), vera))
    }

    @Test
    fun `members never read a raw marker, even on a reply that was stopped before it settled`() {
        val ask = owner("Launch now or wait?")
        val stopped = said(vera, "CHANGED: wait for Q2 data\nRex's October churn settles it: launch.", "react")
        val labelled = said(vera, "Vera: CHANGED: wait\nLaunch.", "react")
        val projected = RoomProjection.project(listOf(ask, stopped, labelled), selfId = rex, hostId = axon, names = names, ownerName = "Sam")
        val text = projected.joinToString("\n") { it.toText() }
        assertFalse(text, text.contains("CHANGED"))
        assertTrue(text, text.contains("Rex's October churn settles it: launch."))
        assertTrue(text, text.contains("Launch."))
        val host = said(axon, "Changed: the endpoint moved to /v2.", "host")
        assertTrue("other turns untouched", RoomProjection.project(listOf(ask, host), rex, axon, names, "Sam").any { it.toText().contains("Changed: the endpoint") })
    }

    @Test
    fun `a marker with no view, or with no answer yet, still reads`() {
        assertEquals(RoomMindChange.Marker("", "Ship now."), RoomMindChange.parse("CHANGED:\nShip now."))
        assertEquals(RoomMindChange.Marker("wait for Q2 da", ""), RoomMindChange.parse("CHANGED: wait for Q2 da"))
        val long = "x".repeat(120)
        assertEquals("the view is kept short", RoomMindChange.WAS_MAX, RoomMindChange.parse("CHANGED: $long\nShip.")!!.view.length)
    }

    @Test
    fun `while it streams the marker never shows, and an unfinished one hides`() {
        assertEquals("", RoomMindChange.withoutMarker("CHANGED: wait for Q2 da"))
        assertEquals("Ship now.", RoomMindChange.withoutMarker("CHANGED: wait for Q2 data\nShip now."))
        assertEquals("no marker, no change", "Ship now.", RoomMindChange.withoutMarker("Ship now."))
        assertEquals("REACT 👍", RoomMindChange.answer(WakeReason.COMEBACK, "CHANGED: the Memmo\nREACT 👍"))
        assertEquals("only the three turns read it", "CHANGED: x\nhi", RoomMindChange.answer(WakeReason.CHIME, "CHANGED: x\nhi"))
    }

    @Test
    fun `a reply still being written with the marker reads as thinking and reaches Telegram without it`() {
        val writing = said(vera, "CHANGED: wait for the Q2 data before we", "react")
        assertEquals(MemberState.THINKING, RoomVisibility.phaseOf(listOf(writing)).first)
        assertFalse(RoomVisibility.visibleWhileStreaming(writing))
        val answering = said(vera, "CHANGED: wait for Q2 data\nRex's October churn settles it: launch.", "react")
        assertEquals(MemberState.WRITING, RoomVisibility.phaseOf(listOf(answering)).first)
        val relayed = me.rerere.rikkahub.service.TelegramRoomRelay.replies(listOf(answering, writing), RoomPresence.EMPTY, axon, names)
        assertEquals(listOf("Rex's October churn settles it: launch.", ""), relayed.map { it.text })
        val host = said(axon, "Changed: the endpoint moved to /v2.", "host")
        assertEquals(
            "only the three turns hide it",
            "Changed: the endpoint moved to /v2.",
            me.rerere.rikkahub.service.TelegramRoomRelay.replies(listOf(host), RoomPresence.EMPTY, axon, names).single().text,
        )
    }

    @Test
    fun `the reply is stored without the marker and records the earlier view`() {
        val reply = said(axon, "CHANGED: the Memmo Alfama\nFair point, Rex — Chiado it is.", "comeback", addressedBy = rex)
        val marker = RoomMindChange.parse(reply.toText())
        val stored = RoomMindChange.stamped(reply, marker)
        assertEquals("Fair point, Rex — Chiado it is.", stored.toText())
        val turn = stored.annotations.filterIsInstance<UIMessageAnnotation.RoomTurn>().single()
        assertEquals("the Memmo Alfama", turn.changedFrom)
        assertEquals("comeback", turn.reason)
        assertEquals(rex.toString(), turn.addressedBy)
        assertEquals("no marker, no change", reply, RoomMindChange.stamped(reply, null))
        val other = said(axon, "Plain words.", "comeback")
        assertEquals("a message without the marker is left alone", other, RoomMindChange.stamped(other, marker))
    }

    @Test
    fun `the three second turns ask for the marker, and no other turn does`() {
        fun cue(reason: WakeReason) = RoomPreamble.cue(RoomCue(reason = reason, ownerName = "Sam", leadName = "Axon", addressedByName = "Rex"))
        listOf(WakeReason.REACT, WakeReason.COMEBACK, WakeReason.HEAR_OUT_REPLY).forEach { reason ->
            assertTrue(reason.name, cue(reason).contains(RoomMindChange.CUE))
        }
        listOf(WakeReason.HOST, WakeReason.CHIME, WakeReason.WAVE, WakeReason.HEAR_OUT, WakeReason.MENTIONED).forEach { reason ->
            assertFalse(reason.name, cue(reason).contains("CHANGED:"))
        }
        assertEquals(
            "If you have changed your mind, begin with CHANGED: <your earlier view in a few words>, then your answer.",
            RoomMindChange.CUE,
        )
    }

    // ---- who changed their mind, and where the mark lands ----

    @Test
    fun `a react round reply that says CHANGED is marked, with its blind first answer`() {
        val ask = owner("Launch now or wait?")
        val veraBlind = said(vera, "Wait for the Q2 data. Churn is unclear.", "wave")
        val rexBlind = said(rex, "Launch now: churn fell to 2% in October.", "wave")
        val veraReact = said(vera, "Rex's October churn settles it: launch.", "react", changedFrom = "wait for Q2 data")
        val marks = RoomMindChange.marks(listOf(ask, veraBlind, rexBlind, veraReact), axon)
        assertEquals(setOf(veraReact.id), marks.keys)
        val mark = marks.getValue(veraReact.id)
        assertEquals(vera, mark.member)
        assertEquals("wait for Q2 data", mark.was)
        assertEquals("its blind first answer", veraBlind.id, mark.firstId)
        assertEquals(veraReact.id, mark.newId)
        assertNull(mark.agreedWith)
    }

    @Test
    fun `a comeback that says CHANGED is marked on the comeback, its first answer the lead's`() {
        val ask = owner("Where should we stay in Lisbon?")
        val lead = said(axon, "The Memmo Alfama. It has a terrace.", "host")
        val pushBack = said(rex, "The Alfama is loud at night; Chiado.", "chime", stance = RoomDissent.PUSH_BACK)
        val comeback = said(axon, "Fair point, Rex — Chiado it is.", "comeback", addressedBy = rex, changedFrom = "the Memmo Alfama")
        val mark = RoomMindChange.marks(listOf(ask, lead, pushBack, comeback), axon).values.single()
        assertEquals(comeback.id, mark.messageId)
        assertEquals(axon, mark.member)
        assertEquals("the Memmo Alfama", mark.was)
        assertEquals(lead.id, mark.firstId)
    }

    @Test
    fun `an answer to a dissenter's case that says CHANGED reaches back to the round being heard out`() {
        val ask = owner("Launch now or wait?")
        val lead = said(axon, "Launch now.", "host").thumbsUp(juno)
        val veraBack = said(vera, "Wait for Q2.", "chime", stance = RoomDissent.PUSH_BACK)
        val junoAdd = said(juno, "Launch, and watch churn closely.", "chime", stance = RoomDissent.ADD, gist = "Launch and watch churn")
        val hear = hearOut(vera)
        val case = said(vera, "Q2 data shows churn doubling in week 3.", "hear_out")
        val junoNow = said(juno, "Week-3 churn is new to me: wait.", "hear_out_reply", addressedBy = vera, changedFrom = "")
        val marks = RoomMindChange.marks(listOf(ask, lead, veraBack, junoAdd, hear, case, junoNow), axon)
        val mark = marks.getValue(junoNow.id)
        assertEquals(juno, mark.member)
        assertEquals("its reply in the round heard out", junoAdd.id, mark.firstId)
        assertEquals("no view given: that reply's gist", "Launch and watch churn", mark.was)
        assertEquals(1, marks.size)
    }

    @Test
    fun `a host that concedes with a thumbs-up is marked on its own answer`() {
        val ask = owner("Where should we stay in Lisbon?")
        val lead = said(axon, "The Memmo Alfama is the pick. It has a terrace and a pool.", "host")
        val pushBack = said(rex, "The Alfama is loud at night; Chiado.", "chime", stance = RoomDissent.PUSH_BACK).thumbsUp(axon)
        val mark = RoomMindChange.marks(listOf(ask, lead, pushBack), axon).values.single()
        assertEquals("the mark sits on its earlier reply", lead.id, mark.messageId)
        assertEquals(axon, mark.member)
        assertEquals("its first sentence", "The Memmo Alfama is the pick.", mark.was)
        assertEquals(lead.id, mark.firstId)
        assertNull("no reply of its own", mark.newId)
        assertEquals(pushBack.id, mark.agreedWith)
    }

    @Test
    fun `a thumbs-up on the dissenter's case from one that had not pushed back is marked on its earlier reply`() {
        val ask = owner("Launch now or wait?")
        val lead = said(axon, "Launch now. The numbers are fine.", "host").thumbsUp(juno)
        val veraBack = said(vera, "Wait for Q2.", "chime", stance = RoomDissent.PUSH_BACK)
        val junoAdd = said(juno, "Launch, and watch churn closely.", "chime", stance = RoomDissent.ADD, gist = "Launch and watch churn")
        val hear = hearOut(vera)
        val case = said(vera, "Q2 data shows churn doubling in week 3.", "hear_out").thumbsUp(juno).thumbsUp(axon, kind = "agree")
        val marks = RoomMindChange.marks(listOf(ask, lead, veraBack, junoAdd, hear, case), axon)
        assertEquals(setOf(junoAdd.id, lead.id), marks.keys)
        assertEquals("Launch and watch churn", marks.getValue(junoAdd.id).was)
        assertEquals(case.id, marks.getValue(junoAdd.id).agreedWith)
        assertEquals("Launch now.", marks.getValue(lead.id).was)
        assertEquals(axon, marks.getValue(lead.id).member)
    }

    @Test
    fun `no change of mind, no mark`() {
        val ask = owner("Where should we stay in Lisbon?")
        val lead = said(axon, "The Memmo Alfama.", "host").thumbsUp(juno)
        val add = said(rex, "Book by May.", "chime", stance = RoomDissent.ADD).thumbsUp(axon)
        val pushBack = said(vera, "Too loud.", "chime", stance = RoomDissent.PUSH_BACK).thumbsUp(juno)
        val comeback = said(axon, "It has double glazing.", "comeback", addressedBy = vera)
        val chimeWithView = said(juno, "Fine by me.", "chime", changedFrom = "Chiado")
        assertTrue(
            "a 👍 on the lead, the host's 👍 on an add, a chime-in's 👍 on a push back, a comeback without CHANGED, a first turn",
            RoomMindChange.marks(listOf(ask, lead, add, pushBack, comeback, chimeWithView), axon).isEmpty(),
        )
    }

    @Test
    fun `in a hearing, a thumbs-up from one that pushed back too, on another reply, or with no earlier reply, is no mark`() {
        val ask = owner("Launch now or wait?")
        val lead = said(axon, "Launch now.", "host")
        val veraBack = said(vera, "Wait for Q2.", "chime", stance = RoomDissent.PUSH_BACK)
        val rexBack = said(rex, "Wait a month.", "chime", stance = RoomDissent.PUSH_BACK)
        val hear = hearOut(vera)
        val case = said(vera, "Q2 data shows churn doubling.", "hear_out").thumbsUp(rex).thumbsUp(juno)
        val axonReply = said(axon, "Still launch.", "hear_out_reply", addressedBy = vera).thumbsUp(rex)
        assertTrue(RoomMindChange.marks(listOf(ask, lead, veraBack, rexBack, hear, case, axonReply), axon).isEmpty())
    }

    @Test
    fun `was is the stored gist, else the first sentence, kept to 80 characters`() {
        assertEquals("Too loud at night", RoomMindChange.wasOf(said(rex, "The Alfama is loud. Chiado.", "chime", stance = RoomDissent.PUSH_BACK, gist = "Too loud at night")))
        assertEquals("The Alfama is loud.", RoomMindChange.wasOf(said(rex, "The Alfama is loud. Chiado is quieter.", "chime")))
        assertEquals("先等第二季度的数据。", RoomMindChange.wasOf(said(rex, "先等第二季度的数据。流失率还不清楚。", "wave")))
        val long = RoomMindChange.wasOf(said(rex, "word ".repeat(40).trim(), "wave"))!!
        assertTrue(long, long.length <= RoomMindChange.WAS_MAX)
        assertTrue(long, long.endsWith("…"))
    }

    // ---- what moved it: the one fast call ----

    private fun comebackRound(): Triple<List<UIMessage>, UIMessage, UIMessage> {
        val ask = owner("Where should we stay in Lisbon?")
        val lead = said(axon, "The Memmo Alfama. It has a terrace.", "host")
        val pushBack = said(rex, "The Alfama is loud at night, so I'd stay in Chiado. Bars close at 2am.", "chime", stance = RoomDissent.PUSH_BACK)
        val junoAdd = said(juno, "Book by May either way.", "chime", stance = RoomDissent.ADD)
        val comeback = said(axon, "Fair point, Rex — Chiado it is.", "comeback", addressedBy = rex, changedFrom = "the Memmo Alfama")
        return Triple(listOf(ask, lead, pushBack, junoAdd, comeback), lead, comeback)
    }

    @Test
    fun `the call reads the first answer, the new one and the colleagues of that round`() {
        val (messages, lead, comeback) = comebackRound()
        val mark = RoomMindChange.marks(messages, axon).getValue(comeback.id)
        val context = RoomMindChange.context(messages, axon, mark, names)!!
        assertEquals("Axon", context.name)
        assertEquals(lead.toText(), context.first)
        assertEquals(comeback.toText(), context.now)
        assertEquals(listOf(rex, juno), context.colleagues.map { it.member })
        val prompt = RoomMindChange.prompt(context)
        assertTrue(prompt, prompt.contains(lead.toText()))
        assertTrue(prompt, prompt.contains(comeback.toText()))
        assertTrue(prompt, prompt.contains("<msg from=\"Rex\">"))
        assertTrue(prompt, prompt.contains("Bars close at 2am."))
        assertTrue(prompt, prompt.contains("LABEL: new fact"))
        assertTrue(prompt, prompt.contains("LABEL: majority"))
        assertTrue(prompt, prompt.contains("SENTENCE:"))
    }

    @Test
    fun `a thumbs-up change tells the call what it agreed with, and a hearing reads the round heard out`() {
        val ask = owner("Launch now or wait?")
        val lead = said(axon, "Launch now.", "host")
        val veraBack = said(vera, "Wait for Q2.", "chime", stance = RoomDissent.PUSH_BACK)
        val junoAdd = said(juno, "Launch, and watch churn.", "chime", stance = RoomDissent.ADD)
        val hear = hearOut(vera)
        val case = said(vera, "Q2 data shows churn doubling in week 3.", "hear_out").thumbsUp(juno)
        val messages = listOf(ask, lead, veraBack, junoAdd, hear, case)
        val mark = RoomMindChange.marks(messages, axon).getValue(junoAdd.id)
        val context = RoomMindChange.context(messages, axon, mark, names)!!
        assertEquals(junoAdd.toText(), context.first)
        assertNull(context.now)
        assertEquals("Vera", context.agreedWith)
        assertEquals("both rounds, in order, without Juno", listOf(axon, vera, vera), context.colleagues.map { it.member })
        assertTrue(RoomMindChange.prompt(context).contains("👍"))
    }

    @Test
    fun `the label and the sentence parse strictly, the sentence only when it is verbatim`() {
        val (messages, _, comeback) = comebackRound()
        val colleagues = RoomMindChange.context(messages, axon, RoomMindChange.marks(messages, axon).getValue(comeback.id), names)!!.colleagues
        assertEquals(
            RoomMindChange.Explanation(RoomMindChange.NEW_FACT, "Bars close at 2am.", rex),
            RoomMindChange.parseExplanation("LABEL: new fact\nSENTENCE: Bars close at 2am. — Rex", colleagues),
        )
        assertEquals(
            "bold labels, quotes, spacing and case",
            RoomMindChange.Explanation(RoomMindChange.MAJORITY, "The Alfama is loud at night, so I'd stay in Chiado.", rex),
            RoomMindChange.parseExplanation(
                "**LABEL:** Majority.\n**SENTENCE:** \"The Alfama is loud  at night,\nso I'd stay in Chiado.\" — rex",
                colleagues,
            ),
        )
        assertEquals(
            "a paraphrase drops the quote, the label stays",
            RoomMindChange.Explanation(RoomMindChange.NEW_FACT, null, null),
            RoomMindChange.parseExplanation("LABEL: new fact\nSENTENCE: The bars stay open late. — Rex", colleagues),
        )
        assertEquals(
            "a sentence put on the wrong colleague is dropped",
            RoomMindChange.Explanation(RoomMindChange.NEW_FACT, null, null),
            RoomMindChange.parseExplanation("LABEL: new fact\nSENTENCE: Bars close at 2am. — Juno", colleagues),
        )
        assertEquals(
            "an unknown label is no label",
            RoomMindChange.Explanation(null, "Book by May either way.", juno),
            RoomMindChange.parseExplanation("LABEL: persuasion\nSENTENCE: Book by May either way. – Juno", colleagues),
        )
        assertEquals(
            "a word or two is not a sentence, even when it is verbatim",
            RoomMindChange.Explanation(RoomMindChange.NEW_FACT, null, null),
            RoomMindChange.parseExplanation("LABEL: new fact\nSENTENCE: Chiado — Rex", colleagues),
        )
        assertEquals(
            RoomMindChange.Explanation(RoomMindChange.NEW_FACT, null, null),
            RoomMindChange.parseExplanation("LABEL: new fact\nSENTENCE: stay in Chiado — Rex", colleagues),
        )
        assertNull("nothing usable", RoomMindChange.parseExplanation("I think Rex convinced Axon.", colleagues))
        assertNull(RoomMindChange.parseExplanation("LABEL: vibes\nSENTENCE: nope — Nobody", colleagues))
    }

    @Test
    fun `what the call found is kept on the reply and read back, so it is never asked again`() {
        val (_, _, comeback) = comebackRound()
        assertNull(RoomMindChange.explanationOf(comeback))
        val found = RoomMindChange.Explanation(RoomMindChange.NEW_FACT, "Bars close at 2am.", rex)
        val stored = RoomMindChange.explained(comeback, found)
        val back = JsonInstant.decodeFromString<UIMessage>(JsonInstant.encodeToString(UIMessage.serializer(), stored))
        assertEquals(found, RoomMindChange.explanationOf(back))
        assertEquals("the earlier view stays", "the Memmo Alfama", back.annotations.filterIsInstance<UIMessageAnnotation.RoomTurn>().single().changedFrom)
        assertEquals(
            "a label alone is kept too",
            RoomMindChange.Explanation(RoomMindChange.MAJORITY, null, null),
            RoomMindChange.explanationOf(RoomMindChange.explained(comeback, RoomMindChange.Explanation(RoomMindChange.MAJORITY, null, null))),
        )
        val bare = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("x")))
        assertEquals("nowhere to keep it", bare, RoomMindChange.explained(bare, found))
    }

    @Test
    fun `a reply saved before the trail existed decodes with none of its fields`() {
        val old = """{"id":"${Uuid.random()}","role":"assistant","parts":[{"type":"text","text":"Fair point."}],""" +
            """"annotations":[{"type":"room_turn","reason":"comeback","addressedBy":"$rex","stance":null}],"speakerId":"$axon"}"""
        val turn = JsonInstant.decodeFromString<UIMessage>(old).annotations.filterIsInstance<UIMessageAnnotation.RoomTurn>().single()
        assertEquals("comeback", turn.reason)
        assertNull(turn.changedFrom)
        assertNull(turn.changeLabel)
        assertNull(turn.changeQuote)
        assertNull(turn.changeBy)
        assertTrue(RoomMindChange.marks(listOf(owner("Q"), JsonInstant.decodeFromString<UIMessage>(old)), axon).isEmpty())
    }
}
