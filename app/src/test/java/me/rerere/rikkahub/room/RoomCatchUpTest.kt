package me.rerere.rikkahub.room

import kotlinx.datetime.LocalDateTime
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.Reaction
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.withReaction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * C4 - catch me up. Coming back to a room with unseen activity shows "Since you left · N rounds ·
 * <who settled what> · 1 question waits for you" with the faces of who spoke. Built from what the
 * app already has (the seen mark, the transcript, the round record, the standing), never a model.
 */
class RoomCatchUpTest {

    private val axon = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001")
    private val rex = Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002")
    private val vera = Uuid.parse("cccccccc-0000-0000-0000-000000000003")
    private val juno = Uuid.parse("dddddddd-0000-0000-0000-000000000004")
    private val mia = Uuid.parse("eeeeeeee-0000-0000-0000-000000000005")
    private val kai = Uuid.parse("ffffffff-0000-0000-0000-000000000006")
    private val names = mapOf(axon to "Axon", rex to "Rex", vera to "Vera", juno to "Juno", mia to "Mia", kai to "Kai")

    private val words = RoomCatchUpCard.Words(
        since = "Since you left",
        picked = "%1\$s picked %2\$s",
        agreed = "Agreed: %1\$s",
        agree = "%1\$s agree",
        dissents = "%1\$s dissents",
        and = "%1\$s and %2\$s",
        separator = ", ",
    )

    private fun at(minute: Int) = LocalDateTime(2026, 11, 27, 9, minute, 0)

    private fun ms(minute: Int) = RoomSeen.msOf(at(minute))

    private fun owner(text: String, minute: Int, origin: String? = null, tag: UIMessageAnnotation.RoomTurn? = null) = UIMessage(
        role = MessageRole.USER,
        parts = listOf(UIMessagePart.Text(text)),
        createdAt = at(minute),
        appOrigin = origin,
        annotations = listOfNotNull(tag),
    )

    private fun said(member: Uuid, text: String, minute: Int, reason: String = "host", stance: String? = null) = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(UIMessagePart.Text(text)),
        createdAt = at(minute),
        speakerId = member,
        annotations = listOf(UIMessageAnnotation.RoomTurn(reason = reason, stance = stance)),
    )

    private fun UIMessage.agreedBy(member: Uuid) =
        copy(annotations = annotations.withReaction(Reaction(RoomCommit.AGREE_EMOJI, member.toString(), kind = "agree")))

    private fun visit(seen: Long?, upTo: Int = 59, typedHere: Set<Uuid> = emptySet()) =
        RoomCatchUpVisit(seenMs = seen, upToMs = ms(upTo), typedHere = typedHere)

    private fun card(
        messages: List<UIMessage>,
        visit: RoomCatchUpVisit,
        record: RoomRoundRecord? = null,
        standing: RoomStanding? = null,
    ) = RoomCatchUp.card(messages, visit, hostId = axon, names = names, record = record, standing = standing)

    private fun RoomCatchUpCard.line(rounds: String, waiting: String? = null) =
        text(words.copy(rounds = rounds, waiting = waiting), names::get)

    /** The store, in memory. */
    private class Marks(var mark: Long? = null, val typed: Set<Uuid> = emptySet()) : RoomSeenMarks {
        override fun mark(room: Uuid): Long? = mark
        override fun advance(room: Uuid, newestMs: Long?) {
            mark = RoomSeen.next(mark, newestMs)
        }
        override fun typedHere(room: Uuid): Set<Uuid> = typed
    }

    // ---- visits ----

    @Test
    fun `each time the room comes back on screen is a new visit, even on a screen made again`() {
        val marks = Marks(mark = ms(2))
        val visits = RoomSeenVisits(Uuid.random(), marks)
        val before = listOf(owner("Hi", 1), said(axon, "Hello.", 2))
        visits.begin()
        val first = visits.see(newestShownMs = ms(2), newestMs = ms(2))!!
        assertNull(card(before, first))
        visits.leave(ms(2))

        // Away, the room talks over Telegram. The chat screen is made again (the view model stays):
        // its resume begins a new visit, which notes the mark as it stood and reaches the newest.
        val after = before + owner("Book it?", 10) + said(axon, "Booked for 8.", 11)
        visits.begin()
        val second = visits.see(newestShownMs = ms(11), newestMs = ms(11))!!
        assertEquals(ms(2), second.seenMs)
        assertEquals(ms(11), second.upToMs)
        assertEquals(1, card(after, second)!!.rounds)
        assertEquals(ms(11), marks.mark)
    }

    @Test
    fun `in one visit a reply that lands while he watches makes no card, and put away it stays away`() {
        val marks = Marks(mark = ms(2))
        val visits = RoomSeenVisits(Uuid.random(), marks)
        val before = listOf(owner("Hi", 1), said(axon, "Hello.", 2))
        visits.begin()
        val visit = visits.see(newestShownMs = ms(2), newestMs = ms(2))!!
        val watching = before + owner("And now?", 5) + said(rex, "Now this.", 6, reason = "chime")
        assertEquals(visit, visits.see(newestShownMs = ms(6), newestMs = ms(6)))
        assertNull(card(watching, visit))
        assertEquals(ms(6), marks.mark)

        val away = watching + said(vera, "Later news.", 20)
        visits.leave(ms(6))
        visits.begin()
        val next = visits.see(newestShownMs = ms(20), newestMs = ms(20))!!
        assertNotNull(card(away, next))
        assertTrue(visits.dismiss()!!.dismissed)
        assertNull(card(away, visits.see(newestShownMs = ms(20), newestMs = ms(20))!!))
        visits.begin()
        assertFalse(visits.see(newestShownMs = ms(20), newestMs = ms(20))!!.dismissed)
    }

    // ---- the seen mark ----

    @Test
    fun `left mid-round, the replies that finished after he left make a card`() {
        val ask = owner("Plan Saturday?", 10)
        val hike = said(axon, "A hike.", 11)
        val museum = said(rex, "The museum.", 12, reason = "chime")
        val before = listOf(owner("Hi", 1), said(axon, "Hello.", 2))
        // He leaves with both still being written: a reply counts from its finish, else its start.
        val mark = RoomSeen.newestMs(before + listOf(ask, hike, museum))!!
        assertEquals(ms(12), mark)

        val finished = before + listOf(ask, hike.copy(finishedAt = at(15)), museum.copy(finishedAt = at(20)))
        val built = card(finished, visit(seen = mark, typedHere = setOf(ask.id)))!!
        assertEquals(listOf(axon, rex), built.faces)
        assertEquals(hike.id, built.firstId)
        // Had he watched them finish, the mark would be past both.
        assertEquals(ms(20), RoomSeen.newestMs(finished))
        assertNull(card(finished, visit(seen = ms(20), typedHere = setOf(ask.id))))

        // Back while both were still being written: they finish as he watches and stay off the card.
        val back = visit(seen = mark, upTo = 14, typedHere = setOf(ask.id))
        assertNull(card(finished, back))
        // One begun after he left stays on it, though it finished as he watched.
        val late = said(vera, "Or both.", 13, reason = "chime").copy(finishedAt = at(18))
        assertEquals(listOf(vera), card(finished + late, back)!!.faces)
    }

    @Test
    fun `a round that ends in a folded near-copy gives no card on the next visit`() {
        val ask = owner("Train or plane?", 10)
        val lead = said(axon, "The train.", 11).copy(finishedAt = at(12))
        // Rex's near-copy settles last; it shows as "Rex agrees" under Axon's reply.
        val fold = said(rex, "The train, yes.", 11, reason = "duplicate").copy(finishedAt = at(14))
        val standup = owner("Morning standup.", 16, origin = RoomDaily.STANDUP_ORIGIN)
        val messages = listOf(owner("Hi", 1), said(axon, "Hello.", 2), ask, lead, fold, standup)

        // He watched the round: the mark reaches the fold, not the app's hidden standup message.
        val mark = RoomSeen.newestShownMs(messages)
        assertEquals(ms(14), mark)
        assertNull(card(messages, visit(seen = mark, typedHere = setOf(ask.id))))
        // A fold he did not see is still news.
        assertNotNull(card(messages, visit(seen = ms(12), typedHere = setOf(ask.id))))
    }

    @Test
    fun `a tap on a reply with no row of its own goes to its round's opener, else the next row`() {
        val ask = owner("Train or plane?", 10)
        val lead = said(axon, "The train.", 11)
        val fold = said(rex, "The train, yes.", 12, reason = "duplicate")
        val next = said(vera, "The plane.", 13, reason = "chime")
        val messages = listOf(owner("Hi", 1), said(axon, "Hello.", 2), ask, lead, fold, next)
        val rows = (messages - fold).map { it.id }.toSet()
        assertEquals(lead.id, RoomCatchUp.rowFor(messages, lead.id, rows::contains))
        assertEquals(ask.id, RoomCatchUp.rowFor(messages, fold.id, rows::contains))

        // The standup's opener is hidden: the nearest row after.
        val standup = owner("Morning standup.", 10, origin = RoomDaily.STANDUP_ORIGIN)
        assertEquals(next.id, RoomCatchUp.rowFor(listOf(standup, fold, next), fold.id, setOf(next.id)::contains))
        assertNull(RoomCatchUp.rowFor(listOf(standup, fold), fold.id) { false })
    }

    @Test
    fun `a room with no mark yet shows no card`() {
        val messages = listOf(owner("Where to eat?", 1), said(axon, "Try the Memmo.", 2))
        assertNull(card(messages, visit(seen = null)))
    }

    @Test
    fun `the mark is the newest shown message, never goes back, and a room with nothing shown starts at zero`() {
        val shown = listOf(owner("Hi", 3), said(axon, "Hello.", 7), said(rex, "Hey.", 5))
        assertEquals(ms(7), RoomSeen.newestMs(shown))
        assertNull(RoomSeen.newestMs(emptyList()))
        assertEquals(0L, RoomSeen.next(current = null, newestMs = null))
        assertEquals(ms(7), RoomSeen.next(current = null, newestMs = ms(7)))
        assertEquals(ms(7), RoomSeen.next(current = ms(7), newestMs = ms(5)))
        assertEquals(ms(9), RoomSeen.next(current = ms(7), newestMs = ms(9)))
    }

    @Test
    fun `his own messages typed in the app are not unseen, his Telegram messages are activity`() {
        val typed = owner("What about Friday?", 10)
        val reply = said(axon, "Friday works.", 11)
        val messages = listOf(owner("Plan the trip", 1), said(axon, "Sure.", 2), typed, reply)

        val here = visit(seen = ms(2), typedHere = setOf(typed.id))
        assertEquals(listOf(reply), RoomCatchUp.unseen(messages, here))
        val fromHere = card(messages, here)!!
        assertEquals(1, fromHere.rounds)
        assertEquals(reply.id, fromHere.firstId)

        // The same message from Telegram: it starts the round he missed, and the card opens on it.
        val away = visit(seen = ms(2))
        assertEquals(listOf(typed, reply), RoomCatchUp.unseen(messages, away))
        val fromTelegram = card(messages, away)!!
        assertEquals(1, fromTelegram.rounds)
        assertEquals(typed.id, fromTelegram.firstId)
        assertEquals(listOf(axon), fromTelegram.faces)
    }

    @Test
    fun `what lands while he is here is not since you left`() {
        val messages = listOf(owner("Hi", 1), said(axon, "Hello.", 2), owner("And now?", 20), said(rex, "Now this.", 21))
        assertNull(card(messages, visit(seen = ms(2), upTo = 2)))
        assertEquals(1, card(messages, visit(seen = ms(2), upTo = 21))!!.rounds)
    }

    @Test
    fun `an aside's line is his own doing, not a round and not unseen`() {
        val line = UIMessage(
            role = MessageRole.USER,
            parts = listOf(UIMessagePart.Text("(Aside with Rex: Baku)")),
            createdAt = at(10),
            appOrigin = RoomAside.ORIGIN,
            annotations = listOf(UIMessageAnnotation.RoomTurn(reason = RoomAside.REASON)),
        )
        val before = listOf(owner("Venue?", 1), said(axon, "Baku.", 2))
        assertNull(card(before + line, visit(seen = ms(2))))
        val after = card(before + line + said(rex, "Booked it.", 11, reason = "continued"), visit(seen = ms(2)))!!
        assertEquals(1, after.rounds)
        assertEquals(listOf(rex), after.faces)
    }

    // ---- rounds ----

    @Test
    fun `rounds count his messages from Telegram and the scheduler`() {
        val messages = listOf(
            owner("Old question", 1), said(axon, "Old answer.", 2),
            owner("Book a table?", 10), said(axon, "Booked for 8.", 11),
            owner("Morning standup.", 20, origin = RoomDaily.STANDUP_ORIGIN), said(rex, "Nothing new from me.", 21, reason = "standup"),
            owner("Any rain tomorrow?", 30), said(vera, "Light rain after 3.", 31),
        )
        val built = card(messages, visit(seen = ms(2)))!!
        assertEquals(3, built.rounds)
        assertEquals("Since you left · 3 rounds", built.line(rounds = "3 rounds"))
    }

    @Test
    fun `replies with no owner message, as in a standup, still make one round`() {
        val standup = owner("Morning standup.", 5, origin = RoomDaily.STANDUP_ORIGIN)
        val messages = listOf(standup, said(axon, "Today: the venue.", 6, reason = "standup"), said(rex, "Flights are up.", 12, reason = "standup"))
        // He saw the standup open; Rex spoke after he left.
        val built = card(messages, visit(seen = ms(6)))!!
        assertEquals(1, built.rounds)
        assertEquals(listOf(rex), built.faces)
    }

    @Test
    fun `no member reply means no card`() {
        val pass = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("")),
            createdAt = at(11),
            speakerId = rex,
            stopReason = RoomPass.FAILED_STOP_REASON,
        )
        val messages = listOf(owner("Hi", 1), said(axon, "Hello.", 2), owner("Still there?", 10), pass)
        assertNull(card(messages, visit(seen = ms(2))))
    }

    @Test
    fun `a whisper and its answer are included`() {
        val whisper = owner(
            "Just between us: is Vera right?",
            10,
            tag = UIMessageAnnotation.RoomTurn(reason = "whisper", addressedBy = rex.toString()),
        )
        val answer = said(rex, "Mostly, yes.", 11, reason = "whisper")
        val messages = listOf(owner("Hi", 1), said(axon, "Hello.", 2), whisper, answer)
        val built = card(messages, visit(seen = ms(2)))!!
        assertEquals(listOf(rex), built.faces)
        assertEquals(whisper.id, built.firstId)
        // Typed here, his whisper is his own; Rex's answer still is news.
        assertEquals(answer.id, card(messages, visit(seen = ms(2), typedHere = setOf(whisper.id)))!!.firstId)
    }

    // ---- who settled what ----

    @Test
    fun `a vote settles with who picked the winning option`() {
        val ask = owner("Decide: Bolt or Uber?", 10)
        val messages = listOf(
            owner("Hi", 1), said(axon, "Hello.", 2),
            ask,
            said(rex, "CHOICE: Bolt\nCONFIDENCE: 80%\nWHY: cheaper", 11, reason = "everyone"),
            said(axon, "CHOICE: Uber\nCONFIDENCE: 60%\nWHY: more cars", 11, reason = "everyone"),
            said(vera, "CHOICE: bolt, at night\nCONFIDENCE: 70%\nWHY: faster", 12, reason = "everyone"),
        )
        val built = card(messages, visit(seen = ms(2)))!!
        assertEquals(RoomCatchUpSettled.Picked(listOf(rex, vera), "Bolt"), built.settled)
        assertEquals("Since you left · 1 round · Rex and Vera picked Bolt", built.line(rounds = "1 round"))

        // A tie picks nothing.
        val tie = messages.dropLast(1)
        assertNull(card(tie, visit(seen = ms(2)))!!.settled)
    }

    @Test
    fun `the round's standing says what they settled`() {
        val ask = owner("Where to stay?", 10)
        val messages = listOf(owner("Hi", 1), said(axon, "Hello.", 2), ask, said(axon, "The Memmo.", 11), said(rex, "The Memmo, yes.", 12, reason = "chime"))
        val standing = RoomStanding(agreed = "the Memmo Alfama", anchorId = ask.id.toString())
        val built = card(messages, visit(seen = ms(2)), standing = standing)!!
        assertEquals(RoomCatchUpSettled.Agreed("the Memmo Alfama", dissenter = null), built.settled)
        assertEquals("Since you left · 1 round · Agreed: the Memmo Alfama", built.line(rounds = "1 round"))

        // A standing about another round says nothing here.
        assertNull(card(messages, visit(seen = ms(2)), standing = standing.copy(anchorId = Uuid.random().toString()))!!.settled)
    }

    @Test
    fun `the round line says who agrees and who dissents`() {
        val ask = owner("Train or plane?", 10)
        val lead = said(axon, "The train.", 11).agreedBy(rex)
        val messages = listOf(
            owner("Hi", 1), said(axon, "Hello.", 2),
            ask, lead,
            said(rex, "Train, it's faster door to door.", 12, reason = "chime", stance = RoomDissent.ADD),
            said(vera, "The plane is cheaper this week.", 12, reason = "chime", stance = RoomDissent.PUSH_BACK),
        )
        val record = RoomRoundRecord(anchorId = ask.id.toString(), outcomes = listOf(RoomMemberOutcome(rex.toString(), "spoke")))
        val built = card(messages, visit(seen = ms(2)), record = record)!!
        assertEquals(RoomCatchUpSettled.Agree(listOf(rex, axon), dissenter = vera), built.settled)
        assertEquals("Since you left · 1 round · Rex and Axon agree · Vera dissents", built.line(rounds = "1 round"))

        // No record for this round, or a round that did not settle: no clause.
        assertNull(card(messages, visit(seen = ms(2)))!!.settled)
        assertNull(card(messages, visit(seen = ms(2)), record = record.copy(stopped = true))!!.settled)
    }

    @Test
    fun `nothing settled leaves the clause out`() {
        val messages = listOf(owner("Hi", 1), said(axon, "Hello.", 2), owner("Weather?", 10), said(axon, "Sunny.", 11))
        val record = RoomRoundRecord(anchorId = messages[2].id.toString())
        val built = card(messages, visit(seen = ms(2)), record = record)!!
        assertNull(built.settled)
        assertEquals("Since you left · 1 round", built.line(rounds = "1 round"))
    }

    // ---- a question waits ----

    @Test
    fun `a question waits only on what the app already marks`() {
        val ask = owner("Send the invite?", 10)
        val approval = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Text("I'll send it now."),
                UIMessagePart.Tool(toolCallId = "c1", toolName = "send_email", input = "{}", approvalState = ToolApprovalState.Pending),
            ),
            createdAt = at(11),
            speakerId = axon,
        )
        val asking = said(rex, "Do you want the long version?", 12, reason = "chime")
        val hand = RoomRoundRecord(
            anchorId = ask.id.toString(),
            outcomes = listOf(RoomMemberOutcome(vera.toString(), "passed", gist = "the venue closes at 6")),
        )
        val messages = listOf(owner("Hi", 1), said(axon, "Hello.", 2), ask, approval, asking)

        // A reply ending in "?" is not a question waiting for him.
        assertEquals(0, card(messages.dropLast(2) + asking, visit(seen = ms(2)))!!.waiting)
        // A step to approve waits; so does a raised hand of this round.
        assertEquals(1, card(messages, visit(seen = ms(2)))!!.waiting)
        val both = card(messages, visit(seen = ms(2)), record = hand)!!
        assertEquals(2, both.waiting)
        assertEquals(
            "Since you left · 1 round · 2 questions wait for you",
            both.line(rounds = "1 round", waiting = "2 questions wait for you"),
        )
        // A raised hand from a round he saw is not news.
        val oldHand = hand.copy(anchorId = messages[0].id.toString())
        assertEquals(1, card(messages, visit(seen = ms(2)), record = oldHand)!!.waiting)
    }

    // ---- faces ----

    @Test
    fun `faces come in the order they first spoke, four at most and the rest counted`() {
        val stranger = Uuid.random()
        val messages = listOf(
            owner("Hi", 1), said(axon, "Hello.", 2),
            owner("Ideas for Saturday?", 10),
            said(vera, "A hike.", 11),
            said(rex, "The museum.", 12, reason = "chime"),
            said(vera, "Or both.", 13, reason = "reply"),
            said(stranger, "Picnic.", 14, reason = "chime"),
            said(axon, "Hike first.", 15),
            said(juno, "Cinema.", 16, reason = "chime"),
            said(mia, "Market.", 17, reason = "chime"),
            said(kai, "Swim.", 18, reason = "chime"),
        )
        val built = card(messages, visit(seen = ms(2)))!!
        assertEquals(listOf(vera, rex, axon, juno), built.faces)
        assertEquals(2, built.moreFaces)

        val few = card(messages.take(5), visit(seen = ms(2)))!!
        assertEquals(listOf(vera, rex), few.faces)
        assertEquals(0, few.moreFaces)
    }

    @Test
    fun `the whole card reads in one line`() {
        val ask = owner("Decide: Bolt or Uber?", 20)
        val messages = listOf(
            owner("Hi", 1), said(axon, "Hello.", 2),
            owner("Book the airport ride", 10), said(axon, "On it.", 11),
            ask,
            said(rex, "CHOICE: Bolt\nCONFIDENCE: 80%", 21, reason = "everyone"),
            said(vera, "CHOICE: Bolt\nCONFIDENCE: 70%", 21, reason = "everyone"),
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Text("CHOICE: Uber"),
                    UIMessagePart.Tool(toolCallId = "c2", toolName = "ask_user", input = "{}", approvalState = ToolApprovalState.Pending),
                ),
                createdAt = at(22),
                speakerId = axon,
            ),
        )
        val built = card(messages, visit(seen = ms(2)))
        assertNotNull(built)
        assertEquals(listOf(axon, rex, vera), built!!.faces)
        assertEquals(
            "Since you left · 2 rounds · Rex and Vera picked Bolt · 1 question waits for you",
            built.line(rounds = "2 rounds", waiting = "1 question waits for you"),
        )
    }
}
