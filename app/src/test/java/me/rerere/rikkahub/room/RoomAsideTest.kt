package me.rerere.rikkahub.room

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.Reaction
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.withReaction
import me.rerere.rikkahub.data.db.dao.RoomConfigRow
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.ui.components.room.roomStandingIndex
import me.rerere.rikkahub.ui.pages.today.todayRooms
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * C3 - take it aside: the aside's linkage, its purpose, the line it brings back ("Aside · Rex,
 * Vera: <result>"), how the members read that line, and that posting it never starts a round.
 */
class RoomAsideTest {

    private val axon = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001")
    private val rex = Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002")
    private val vera = Uuid.parse("cccccccc-0000-0000-0000-000000000003")
    private val names = mapOf(axon to "Axon", rex to "Rex", vera to "Vera")
    private val aside = Uuid.parse("dddddddd-0000-0000-0000-000000000004")

    private fun owner(text: String) = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text(text)))

    private fun said(member: Uuid, text: String, reason: String? = null) = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(UIMessagePart.Text(text)),
        speakerId = member,
        annotations = listOfNotNull(reason?.let { UIMessageAnnotation.RoomTurn(reason = it) }),
    )

    private fun room(vararg messages: UIMessage, config: RoomConfig = RoomConfig()) = Conversation(
        assistantId = axon,
        title = "Trip planning",
        messageNodes = messages.map { it.toMessageNode() },
        participants = listOf(axon, rex, vera),
        roomHostId = axon,
        roomMode = RoomMode.MENTION,
        roomConfig = config,
    )

    private fun line(result: String = "settled on the Baku venue", id: Uuid = aside) =
        RoomAside.line(id, listOf(rex, vera), "Rex, Vera", result)

    // ---- the result line ----

    @Test
    fun `names join with a comma and blanks are left out`() {
        assertEquals("", RoomAside.names(emptyList()))
        assertEquals("Rex", RoomAside.names(listOf("Rex")))
        assertEquals("Rex, Vera", RoomAside.names(listOf("Rex", " Vera ")))
        assertEquals("Rex", RoomAside.names(listOf("Rex", "  ")))
        assertEquals("Rex、Vera", RoomAside.names(listOf("Rex", "Vera"), separator = "、"))
    }

    @Test
    fun `the summary becomes one short line`() {
        assertEquals("settled on the Baku venue", RoomAside.cleanResult("settled on the Baku venue."))
        assertEquals("Baku venue, booked for Friday", RoomAside.cleanResult("\"Baku venue, booked for Friday.\""))
        assertEquals("Baku venue wins", RoomAside.cleanResult("**Result:** Baku venue wins\nBecause it is closer."))
        assertEquals("Baku venue wins", RoomAside.cleanResult("\n\n  Summary: Baku venue wins  \n"))
        assertNull(RoomAside.cleanResult(null))
        assertNull(RoomAside.cleanResult("   \n  "))
        assertNull(RoomAside.cleanResult("\"\""))
    }

    @Test
    fun `a long summary is cut to twelve words`() {
        val long = "they agreed the Baku venue is better because it is closer cheaper and has parking for everyone"
        val result = RoomAside.cleanResult(long)!!
        assertEquals("they agreed the Baku venue is better because it is closer cheaper…", result)
        assertEquals(RoomAside.RESULT_WORDS, result.removeSuffix("…").split(' ').size)
        // A language without spaces is cut by length instead.
        val chinese = "他们".repeat(80)
        assertTrue(RoomAside.cleanResult(chinese)!!.length <= RoomAside.RESULT_MAX + 1)
    }

    @Test
    fun `without a summary the last member reply's first sentence stands in, trimmed`() {
        val replies = listOf(
            said(rex, "Gabala is cheaper."),
            said(vera, "**Baku** wins on transport. Gabala is too far for a Friday."),
        )
        assertEquals("Baku wins on transport", RoomAside.result(null, replies))
        assertEquals("Baku wins on transport", RoomAside.result("   ", replies))
        assertEquals("the venue is Baku", RoomAside.result("the venue is Baku", replies))
        assertEquals("Go with Baku", RoomAside.fallback(listOf(said(vera, "## Go with Baku\n\nIt is closer."))))

        val rambling = said(vera, "Baku " + "and its many good venues near the old city walls ".repeat(10))
        val cut = RoomAside.fallback(listOf(rambling))!!
        assertTrue(cut.endsWith("…"))
        assertTrue(cut.length <= RoomAside.FALLBACK_MAX + 1)
        assertNull(RoomAside.result(null, emptyList()))
    }

    @Test
    fun `the line carries the aside, its members and its result, and is never his`() {
        val posted = line()
        assertEquals(MessageRole.USER, posted.role)
        assertEquals("(Aside with Rex, Vera: settled on the Baku venue)", posted.toText())
        assertTrue(RoomAside.isLine(posted))
        assertFalse(RoomProjection.isOwnerTurn(posted))
        assertFalse(RoomAside.opensRound(posted))
        assertEquals(aside, RoomAside.asideOf(posted))
        assertEquals(listOf(rex, vera), RoomAside.membersOf(posted))
        assertEquals("settled on the Baku venue", RoomAside.resultOf(posted))
        assertEquals("(Aside: Baku)", RoomAside.memberText("", "Baku"))
        assertFalse(RoomAside.isLine(owner("Aside with Rex")))
    }

    @Test
    fun `Done again replaces the line where it stood, not a second one`() {
        val ask = owner("Where do we meet?")
        val first = RoomAside.withLine(room(ask, said(axon, "Baku or Gabala.")), line("leaning to Baku"))
        assertEquals(3, first.currentMessages.size)
        val later = first.copy(messageNodes = first.messageNodes + owner("And dinner?").toMessageNode())

        val again = RoomAside.withLine(later, line("settled on the Baku venue"))
        val lines = again.currentMessages.filter(RoomAside::isLine)
        assertEquals(1, lines.size)
        assertEquals(2, again.currentMessages.indexOf(lines.single()))
        assertEquals("settled on the Baku venue", RoomAside.resultOf(lines.single()))
        assertEquals(first.currentMessages[2].id, lines.single().id)
        assertEquals("And dinner?", again.currentMessages.last().toText())

        // Another aside's line is its own.
        val other = RoomAside.withLine(again, line("Vera books it", id = Uuid.random()))
        assertEquals(2, other.currentMessages.count(RoomAside::isLine))
    }

    // ---- linkage persists ----

    @Test
    fun `a room saved before asides decodes as no aside, and the linkage round-trips`() {
        val old = RoomConfig.decode("""{"purpose":"plan the trip","dailyCapUsd":1.0}""")
        assertNull(old.asideOf)
        assertNull(old.asideFrom)
        assertEquals("plan the trip", old.purpose)

        val from = Uuid.random()
        val linked = RoomConfig(purpose = "talk it through", asideOf = axon, asideFrom = from)
        val back = RoomConfig.decode(RoomConfig.encode(linked))
        assertEquals(axon, back.asideOf)
        assertEquals(from, back.asideFrom)
        // A room of its own writes no aside keys (the drawer tells asides apart by the key).
        assertFalse(RoomConfig.encode(RoomConfig(purpose = "plan")).contains("asideOf"))
        assertTrue(RoomConfig.encode(linked).contains("\"asideOf\""))
    }

    @Test
    fun `a line keeps its aside after a save, and older room turns still decode`() {
        val back = JsonInstant.decodeFromString<UIMessage>(JsonInstant.encodeToString(UIMessage.serializer(), line()))
        assertTrue(RoomAside.isLine(back))
        assertEquals(aside, RoomAside.asideOf(back))
        assertEquals(listOf(rex, vera), RoomAside.membersOf(back))
        assertEquals("settled on the Baku venue", RoomAside.resultOf(back))

        val old = """{"id":"${Uuid.random()}","role":"assistant","parts":[{"type":"text","text":"Baku."}],""" +
            """"annotations":[{"type":"room_turn","reason":"chime"}],"speakerId":"$rex"}"""
        val turn = JsonInstant.decodeFromString<UIMessage>(old).annotations.filterIsInstance<UIMessageAnnotation.RoomTurn>().single()
        assertNull(turn.aside)
        assertNull(turn.asideWith)
    }

    // ---- the aside itself ----

    @Test
    fun `the aside is a room of the picked members, linked to the reply, with the room's ways`() {
        val reply = said(rex, "Gabala is cheaper, but Baku has the trains.")
        val parent = room(
            owner("Where?"),
            reply,
            config = RoomConfig(
                voices = mapOf(rex.toString() to RoomVoice.QUIET, vera.toString() to RoomVoice.NAMED_ONLY, axon.toString() to RoomVoice.CHATTY),
                models = mapOf(rex.toString() to "m-rex", axon.toString() to "m-axon"),
                dailyCapUsd = 2.0,
                purpose = "plan the trip",
                leadFirst = false,
                reactRound = true,
                spend = RoomSpend(day = "2026-11-27", usd = 0.3),
                standupHour = 8,
            ),
        )
        val child = RoomAside.child(parent, reply, listOf(rex, vera), names, "Aside · Rex, Vera")

        assertEquals("Aside · Rex, Vera", child.title)
        assertEquals(rex, child.assistantId)
        assertEquals(rex, child.roomHostId)
        assertEquals(listOf(rex, vera), child.participants)
        assertEquals(RoomMode.MENTION, child.roomMode)
        assertTrue(child.messageNodes.isEmpty())
        val config = child.roomConfig
        assertEquals(parent.id, config.asideOf)
        assertEquals(reply.id, config.asideFrom)
        assertEquals(mapOf(rex.toString() to RoomVoice.QUIET), config.voices)
        assertEquals(mapOf(rex.toString() to "m-rex"), config.models)
        assertEquals(2.0, config.dailyCapUsd, 0.0)
        // The room's old turn-taking switches are read by nothing; the aside takes none of them (B7c).
        assertEquals(RoomConfig().leadFirst, config.leadFirst)
        assertEquals(RoomConfig().reactRound, config.reactRound)
        assertEquals(RoomSpend(), config.spend)
        assertNull(config.standupHour)
        assertEquals(
            "talking through one reply from the room \"Trip planning\". Rex wrote: \"Gabala is cheaper, but Baku has the trains.\"",
            config.purpose,
        )
    }

    @Test
    fun `the quote is cut to about six hundred characters, and a room of one gets it as a note`() {
        val reply = said(axon, "word ".repeat(400))
        val purpose = RoomAside.purpose("", "Axon", reply.toText())
        assertTrue(purpose.startsWith("talking through one reply from the room. Axon wrote: \"word word"))
        assertTrue(purpose.endsWith("…\""))
        assertTrue(purpose.length < RoomAside.QUOTE_MAX + 80)

        val parent = room(owner("Thoughts?"), reply)
        val alone = RoomAside.child(parent, reply, listOf(axon), names, "Aside · Axon")
        assertEquals(listOf(axon), alone.participants)
        val note = alone.currentMessages.single()
        assertEquals(RoomAside.CONTEXT_ORIGIN, note.appOrigin)
        assertFalse(RoomProjection.isOwnerTurn(note))
        assertTrue(note.toText().contains(alone.roomConfig.purpose))
    }

    @Test
    fun `the picker keeps one or two members`() {
        assertEquals(listOf(rex, vera), RoomAside.toggle(listOf(rex), vera))
        assertEquals(listOf(rex, vera), RoomAside.toggle(listOf(rex, vera), axon))
        assertEquals(listOf(vera), RoomAside.toggle(listOf(rex, vera), rex))
        assertEquals(listOf(rex), RoomAside.toggle(listOf(rex), rex))
    }

    @Test
    fun `the purpose reaches the members in full`() {
        val purpose = RoomAside.purpose("Trip planning", "Rex", "word ".repeat(400))
        val rules = RoomPreamble.build(
            self = rex,
            roster = listOf(RoomMemberCard(rex, "Rex", "", isLead = true), RoomMemberCard(vera, "Vera", "", isLead = false)),
            ownerName = "Sam",
            purpose = purpose,
        )
        assertTrue(rules.contains(purpose))
    }

    @Test
    fun `the summary call reads his words and the members' replies, nothing else`() {
        val messages = listOf(
            UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("(From the app: context)")), appOrigin = RoomAside.CONTEXT_ORIGIN),
            owner("Why Baku?"),
            said(rex, "Trains."),
            said(vera, "", reason = "pass"),
            said(vera, "And the venue."),
        )
        assertEquals(
            "Sam: Why Baku?\nRex: Trains.\nVera: And the venue.",
            RoomAside.transcript(messages, hostId = rex, names = names, owner = "Sam"),
        )
        assertEquals(2, RoomAside.memberReplies(messages).size)
        assertTrue(RoomAside.memberReplies(listOf(owner("hello?"))).isEmpty())
        val prompt = RoomAside.prompt("Sam: Why Baku?", "Rex, Vera", "Sam")
        assertTrue(prompt.contains("with Rex, Vera"))
        assertTrue(prompt.contains("at most 12 words"))
    }

    // ---- how the members read it ----

    @Test
    fun `members read the line as plain text, every member, and his turns are unchanged`() {
        val ask = owner("Where?")
        val messages = listOf(ask, said(axon, "Baku or Gabala."), line())
        listOf(axon, rex, vera).forEach { self ->
            val projected = RoomProjection.project(messages, selfId = self, hostId = axon, names = names, ownerName = "Sam")
            val seen = projected.last()
            assertEquals(MessageRole.USER, seen.role)
            assertEquals("(Aside with Rex, Vera: settled on the Baku venue)", seen.toText())
            assertEquals("<msg from=\"Sam\">\nWhere?\n</msg>\n", projected.first().toText())
        }
    }

    // ---- it never wakes a round ----

    @Test
    fun `posting the line changes nothing a round reads`() {
        val ask = owner("Gabala or Sheki?")
        val answer = said(axon, "Gabala: closer and cheaper.").copy(
            annotations = listOf<UIMessageAnnotation>().withReaction(Reaction(RoomCommit.AGREE_EMOJI, rex.toString(), kind = "agree")),
        )
        val chime = said(vera, "Sheki has the better food.")
        val before = listOf(ask, answer, chime)
        val after = before + line()
        val record = RoomRoundRecord(
            anchorId = ask.id.toString(),
            outcomes = listOf(RoomMemberOutcome(axon.toString(), "spoke"), RoomMemberOutcome(vera.toString(), "spoke")),
            workedMs = 21_000,
        )

        // The newest message a round answers is still his.
        assertSame(ask, RoomAside.lastUser(after))
        assertSame(ask, after.lastOrNull(RoomProjection::isOwnerTurn))
        // The closing line and the agreement under it read the same.
        val closing = RoomRoundSummary.of(record, before, hostId = axon)
        assertNotNull(closing)
        assertEquals(closing, RoomRoundSummary.of(record, after, hostId = axon))
        // The round is still one round, with the same replies and no next message.
        val rounds = RoomIndependence.rounds(after)
        assertEquals(1, rounds.size)
        assertEquals(RoomIndependence.rounds(before).single().replies, rounds.single().replies.filterNot(RoomAside::isLine))
        assertNull(rounds.single().next)
        // Where the standing goes, the dissent, and whether it was summed up.
        val standing = roomStandingIndex(before, ask.id.toString())
        assertEquals(standing, roomStandingIndex(after, ask.id.toString()))
        val summedUp = after + said(axon, "Gabala, mostly.", reason = RoomSumUp.SUMMARY_REASON)
        assertTrue(RoomSumUp.summedUp(summedUp, ask.id.toString()))
        assertEquals(RoomDissent.of(ask, before.drop(1), axon, null, names), RoomDissent.of(ask, after.drop(1), axon, null, names))
        // A parked member's reply after the line still resumes the round.
        val parked = record.copy(outcomes = listOf(RoomMemberOutcome(vera.toString(), "parked")))
        val resumed = said(vera, "Sheki, done checking.")
        val withResume = parked.resumed(vera, resumed.id, "spoke", after + resumed)
        assertEquals("spoke", withResume.outcomes.single().outcome)
    }

    // ---- fix round 1 ----

    @Test
    fun `an aside writes no minutes for Today, and Today leaves asides out`() {
        val today = "2026-11-27"
        val minutes = RoomMinutes(today, "Decided: Baku", 10)
        val rows = listOf(
            RoomConfigRow("room", "Trip planning", RoomConfig.encode(RoomConfig(minutes = minutes))),
            RoomConfigRow("aside", "Aside · Rex", RoomConfig.encode(RoomConfig(minutes = minutes, asideOf = axon))),
        )
        assertEquals(listOf("room"), todayRooms(rows, today).map { it.id })
        assertTrue(RoomAside.writesMinutes(RoomConfig()))
        assertFalse(RoomAside.writesMinutes(RoomConfig(asideOf = axon)))
    }

    @Test
    fun `the line remembers the newest reply it read, so a close with nothing new is skipped`() {
        val newest = Uuid.random()
        val posted = RoomAside.line(aside, listOf(rex), "Rex", "Baku", upTo = newest)
        assertEquals(newest, RoomAside.upToOf(posted))
        val saved = JsonInstant.decodeFromString<UIMessage>(JsonInstant.encodeToString(UIMessage.serializer(), posted))
        assertEquals(newest, RoomAside.upToOf(saved))

        val room = listOf(owner("Where?"), saved)
        assertTrue(RoomAside.upToDate(room, aside, newest))
        assertFalse("a newer reply came", RoomAside.upToDate(room, aside, Uuid.random()))
        assertFalse("another aside", RoomAside.upToDate(room, Uuid.random(), newest))
        assertFalse("no line yet", RoomAside.upToDate(listOf(owner("Where?")), aside, newest))
        // A line saved before this was recorded is never taken as up to date.
        assertFalse(RoomAside.upToDate(listOf(line()), aside, newest))
    }

    @Test
    fun `no aside of an aside, and the lines' asides are known`() {
        assertTrue(RoomAside.canTakeAside(RoomConfig()))
        assertFalse(RoomAside.canTakeAside(RoomConfig(asideOf = axon)))
        val other = Uuid.random()
        val messages = listOf(owner("Where?"), line(), said(axon, "Baku."), line(id = other))
        assertEquals(setOf(aside, other), RoomAside.asidesIn(messages))
        assertTrue(RoomAside.asidesIn(listOf(owner("Where?"))).isEmpty())
    }

    // ---- final fix ----

    private fun waitingOn(member: Uuid, text: String) = said(member, text).copy(
        parts = listOf(
            UIMessagePart.Text(text),
            UIMessagePart.Tool(toolCallId = "call-$text", toolName = "book_venue", input = "{}", approvalState = ToolApprovalState.Pending),
        ),
    )

    @Test
    fun `a reply waiting on his approval stays last, so the line goes in before it`() {
        // An approval resumes the last message, and "waiting on you" reads it: they must stay the waiting reply.
        val waiting = waitingOn(rex, "Booking the Baku venue.")
        val posted = RoomAside.withLine(room(owner("Book it"), said(axon, "On it."), waiting), line()).currentMessages
        assertEquals(4, posted.size)
        assertTrue(RoomAside.isLine(posted[2]))
        assertEquals(waiting.id, posted.last().id)

        // Two members waiting: before both.
        val second = waitingOn(vera, "Paying the deposit.")
        val both = RoomAside.withLine(room(owner("Book it"), waiting, second), line()).currentMessages
        assertTrue(RoomAside.isLine(both[1]))
        assertEquals(listOf(waiting.id, second.id), both.drop(2).map { it.id })

        // An answered approval is not waiting: the line goes at the end.
        val answered = waiting.copy(
            parts = listOf(UIMessagePart.Tool(toolCallId = "c", toolName = "book_venue", input = "{}", output = listOf(UIMessagePart.Text("done")))),
        )
        assertTrue(RoomAside.isLine(RoomAside.withLine(room(owner("Book it"), answered), line()).currentMessages.last()))

        // The round still reads the same: the closing line ignores the line between.
        val record = RoomRoundRecord(anchorId = posted.first().id.toString(), outcomes = listOf(RoomMemberOutcome(rex.toString(), "parked")))
        val resumed = record.resumed(rex, waiting.id, "spoke", posted)
        assertEquals("spoke", resumed.outcomes.single().outcome)
    }
}
