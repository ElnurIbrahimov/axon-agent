package me.rerere.rikkahub.room

import kotlinx.datetime.LocalDateTime
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.Reaction
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.withReaction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * The quiet line when a round settles: "Settled · Rex and Axon agree · 38s", its chips, and the
 * receipt behind a long-press. Built from the round's record and the transcript, never a meter.
 */
class RoomClosingLineTest {

    private val axon = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001")
    private val rex = Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002")
    private val juno = Uuid.parse("cccccccc-0000-0000-0000-000000000003")
    private val names = mapOf(axon to "Axon", rex to "Rex", juno to "Juno")

    private val words = RoomRoundSummary.Words(
        settled = "Settled",
        agree = "%1\$s agree",
        answered = "%1\$s answered",
        and = "%1\$s and %2\$s",
        separator = ", ",
    )

    private fun owner(text: String) = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text(text)))

    private fun said(member: Uuid, text: String, reason: String? = null) = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(UIMessagePart.Text(text)),
        speakerId = member,
        annotations = listOfNotNull(reason?.let { UIMessageAnnotation.RoomTurn(reason = it) }),
    )

    private fun UIMessage.reacted(from: String, kind: String, emoji: String = RoomCommit.AGREE_EMOJI) =
        copy(annotations = annotations.withReaction(Reaction(emoji, from, kind = kind)))

    private fun record(anchor: UIMessage, workedMs: Long = 38_000, vararg outcomes: Pair<Uuid, String>) = RoomRoundRecord(
        anchorId = anchor.id.toString(),
        outcomes = outcomes.map { (member, outcome) -> RoomMemberOutcome(member.toString(), outcome) },
        workedMs = workedMs,
    )

    private fun summaryOf(messages: List<UIMessage>, record: RoomRoundRecord) =
        RoomRoundSummary.of(record, messages, hostId = axon)

    private fun RoomRoundSummary.line(seconds: String? = "38s") = text(words, names::get, seconds)

    // ---- the text ----

    @Test
    fun `members who agreed come first, then the one they agreed with`() {
        val ask = owner("Gabala or Sheki?")
        val answer = said(axon, "Gabala: closer and cheaper.").reacted(rex.toString(), kind = "dup")
        val messages = listOf(ask, answer, said(rex, "Gabala, same as Axon.", reason = "duplicate"))
        val summary = summaryOf(messages, record(ask, 38_000, axon to "spoke", rex to "agreed"))!!

        assertEquals(listOf(rex, axon), summary.agreeing)
        assertEquals(38L, summary.seconds)
        assertEquals("Settled · Rex and Axon agree · 38s", summary.line())
    }

    @Test
    fun `three who agree read as a list`() {
        val ask = owner("Is the plan sound?")
        val answer = said(axon, "Yes, ship it.")
            .reacted(rex.toString(), kind = "agree")
            .reacted(juno.toString(), kind = "react")
        val summary = summaryOf(listOf(ask, answer), record(ask))!!

        assertEquals("Settled · Rex, Juno and Axon agree · 38s", summary.line())
    }

    @Test
    fun `without agreement it names who answered`() {
        val ask = owner("Plan the weekend")
        val messages = listOf(ask, said(axon, "Hike on Saturday."), said(rex, "Rain is due; go Sunday."))
        val summary = summaryOf(messages, record(ask))!!

        assertTrue(summary.agreeing.isEmpty())
        assertEquals("Settled · Axon and Rex answered · 38s", summary.line())
        assertEquals("Settled · Axon and Rex answered", summary.line(seconds = null))
    }

    @Test
    fun `an emoji that is not agreement, or his own heart, agrees with nobody`() {
        val ask = owner("Tell me a joke")
        val answer = said(axon, "Two agents walk into a bar.")
            .reacted(rex.toString(), kind = "react", emoji = "😂")
            .reacted("owner", kind = "ack", emoji = "❤️")
        val summary = summaryOf(listOf(ask, answer), record(ask))!!

        assertEquals("Settled · Axon answered · 38s", summary.line())
    }

    @Test
    fun `an older record with no time leaves the seconds out`() {
        val ask = owner("hi")
        val summary = summaryOf(listOf(ask, said(axon, "Hello!")), record(ask, workedMs = 0))!!

        assertNull(summary.seconds)
        assertEquals("Settled · Axon answered", summary.line(seconds = null))
    }

    // ---- when there is no closing line ----

    @Test
    fun `a stopped round, a round waiting on him, or a newer message has no closing line`() {
        val ask = owner("Plan the weekend")
        val messages = listOf(ask, said(axon, "Hike on Saturday."))

        assertNull("stopped", summaryOf(messages, record(ask, 9_000, axon to "stopped")))
        assertNull("stopped before any turn ended", summaryOf(messages, record(ask).copy(stopped = true)))
        assertNull("waiting on his OK", summaryOf(messages, record(ask, 9_000, axon to "parked")))
        assertNull("he wrote again", summaryOf(messages + owner("thanks!"), record(ask)))
        assertNull("no record", RoomRoundSummary.of(null, messages, hostId = axon))
        assertNull("nobody answered", summaryOf(listOf(ask, RoomPass.marker(rex)), record(ask)))
    }

    @Test
    fun `the soft tick comes with the closing line, after a round he watched`() {
        val ask = owner("Plan the weekend")
        val line = summaryOf(listOf(ask, said(axon, "Hike on Saturday.")), record(ask))
        val everyonePassed = summaryOf(listOf(ask, RoomPass.marker(axon), RoomPass.failureMarker(rex)), record(ask))

        assertTrue(RoomRoundSummary.settleBeat(roundSeen = true, closing = line))
        assertFalse("everyone passed or failed: no line, no tick", RoomRoundSummary.settleBeat(roundSeen = true, closing = everyonePassed))
        assertFalse("opening the chat on an old line", RoomRoundSummary.settleBeat(roundSeen = false, closing = line))
    }

    @Test
    fun `the Decide chip puts the question first and keeps his draft after it, for armed Decide`() {
        // Decide is armed, so the draft carries no "Decide:" of its own.
        assertEquals("Gabala or Sheki?", RoomDecide.draft("Gabala or Sheki?", ""))
        assertEquals("Gabala or Sheki? and the budget", RoomDecide.draft("Gabala or Sheki?", "and the budget "))
        assertFalse(RoomDecide.isQuestion(RoomDecide.draft("Gabala or Sheki?", "and the budget")))
        // A second tap does not stack the question again.
        assertEquals("Gabala or Sheki?", RoomDecide.draft("Gabala or Sheki?", "Gabala or Sheki?"))
        // A draft that is a vote already keeps its own question; armed Decide carries the prefix.
        assertEquals("Quba or Sheki?", RoomDecide.draft("Gabala or Sheki?", "Decide: Quba or Sheki?"))
    }

    // ---- the chips ----

    @Test
    fun `sum up is offered for two voices until the summary is there`() {
        val ask = owner("Plan the weekend")
        val two = listOf(ask, said(axon, "Hike on Saturday."), said(rex, "Rain is due; go Sunday."))

        assertEquals(listOf(RoomClosingChip.SUM_UP), summaryOf(two, record(ask))!!.chips(disagreement = false))

        val summed = two + said(axon, "You agree on hiking; the day is open.", reason = RoomSumUp.SUMMARY_REASON)
        assertEquals(emptyList<RoomClosingChip>(), summaryOf(summed, record(ask))!!.chips(disagreement = false))

        val one = listOf(ask, said(axon, "Hike on Saturday."))
        assertEquals(emptyList<RoomClosingChip>(), summaryOf(one, record(ask))!!.chips(disagreement = false))
    }

    @Test
    fun `decide is offered only when they disagree, and not after a vote`() {
        val ask = owner("Gabala or Sheki?")
        val messages = listOf(ask, said(axon, "Gabala."), said(rex, "Sheki, for the old town."))
        val summary = summaryOf(messages, record(ask))!!

        assertFalse(RoomClosingChip.DECIDE in summary.chips(disagreement = false))
        assertTrue(RoomClosingChip.DECIDE in summary.chips(disagreement = true))
        assertEquals("Gabala or Sheki?", summary.question)

        // The split check already found two options: that is a disagreement too.
        val split = UIMessageAnnotation.RoomSplit(emptyList())
        val withSplit = listOf(ask, said(axon, "Gabala."), said(rex, "Sheki.").let { it.copy(annotations = it.annotations + split) })
        assertTrue(RoomClosingChip.DECIDE in summaryOf(withSplit, record(ask))!!.chips(disagreement = false))

        val vote = owner("Decide: Gabala or Sheki?")
        val voted = listOf(vote, said(axon, "CHOICE: Gabala"), said(rex, "CHOICE: Sheki"))
        assertFalse(RoomClosingChip.DECIDE in summaryOf(voted, record(vote))!!.chips(disagreement = true))
    }

    // ---- the receipt ----

    private fun timed(member: Uuid, from: Int, to: Int?, text: String = "x") = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(UIMessagePart.Text(text)),
        speakerId = member,
        createdAt = LocalDateTime(2026, 11, 25, 10, 0, from),
        finishedAt = to?.let { LocalDateTime(2026, 11, 25, 10, 0, it) },
    )

    @Test
    fun `each member's working time and cost, an untagged turn counted for the host`() {
        val turns = listOf(
            timed(rex, from = 0, to = 14),
            timed(axon, from = 0, to = 10),
            timed(axon, from = 20, to = 30),
            // Still unfinished (stopped mid-way): no time to count.
            timed(juno, from = 5, to = null),
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(UIMessagePart.Text("untagged")),
                createdAt = LocalDateTime(2026, 11, 25, 10, 0, 40),
                finishedAt = LocalDateTime(2026, 11, 25, 10, 0, 42),
            ),
        )
        val prices = mapOf(rex to 0.004, axon to 0.010)
        val receipts = roomReceipts(turns, hostId = axon) { group -> prices[group.first().speakerId] }

        assertEquals(
            listOf(
                RoomMemberReceipt(rex.toString(), ms = 14_000, costUsd = 0.004),
                RoomMemberReceipt(axon.toString(), ms = 22_000, costUsd = 0.010),
                RoomMemberReceipt(juno.toString(), ms = 0, costUsd = null),
            ),
            receipts,
        )
    }

    @Test
    fun `a sum-up or a let-them-continue on the same message adds to its time and receipt`() {
        val first = RoomRoundRecord(
            anchorId = "a",
            workedMs = 30_000,
            receipts = listOf(RoomMemberReceipt(rex.toString(), 14_000, 0.004), RoomMemberReceipt(axon.toString(), 16_000, 0.010)),
        )
        val sumUp = RoomRoundRecord(anchorId = "a", workedMs = 8_000, receipts = listOf(RoomMemberReceipt(axon.toString(), 8_000, 0.002)))
        val merged = sumUp.after(first)

        assertEquals(38_000L, merged.workedMs)
        val host = merged.receipts.first { it.member == axon.toString() }
        assertEquals(24_000L, host.ms)
        assertEquals(0.012, host.costUsd!!, 1e-9)
        assertEquals(RoomMemberReceipt(rex.toString(), 14_000, 0.004), merged.receipts.first { it.member == rex.toString() })

        // A price missing on either side: no figure rather than one that is quietly short.
        val unpriced = RoomRoundRecord(anchorId = "a", workedMs = 1_000, receipts = listOf(RoomMemberReceipt(rex.toString(), 1_000, null)))
        assertNull(unpriced.after(first).receipts.first { it.member == rex.toString() }.costUsd)

        // Another message starts from nothing.
        val next = RoomRoundRecord(anchorId = "b", workedMs = 5_000)
        assertEquals(next, next.after(first))
    }

    @Test
    fun `a team task's steps each count from their own start`() {
        // Five back-to-back steps of 10 s. The room's live state keeps the first step's start
        // while the task runs; each step's own start adds up to the 50 s it really took.
        val firstStart = 1_000_000L
        val total = (0 until 5).fold(null as RoomRoundRecord?) { previous, step ->
            val start = firstStart + step * 10_000L
            RoomRoundRecord(anchorId = "task", workedMs = RoomRoundRecord.workedMs(start, start + 10_000L)).after(previous)
        }!!
        assertEquals(50_000L, total.workedMs)
        assertEquals("a clock that ran backwards counts nothing", 0L, RoomRoundRecord.workedMs(5_000, 4_000))
    }

    @Test
    fun `each member keeps its latest outcome on the same message`() {
        val first = RoomRoundRecord(
            anchorId = "a",
            outcomes = listOf(RoomMemberOutcome(rex.toString(), "parked"), RoomMemberOutcome(axon.toString(), "spoke")),
        )
        val sumUp = RoomRoundRecord(anchorId = "a", outcomes = listOf(RoomMemberOutcome(axon.toString(), "spoke")))
        val merged = sumUp.after(first)

        assertEquals(
            listOf(RoomMemberOutcome(rex.toString(), "parked"), RoomMemberOutcome(axon.toString(), "spoke")),
            merged.outcomes,
        )
        // Rex still waits on his OK from the first part: no closing line yet, after a reload too.
        val ask = owner("Book it")
        val messages = listOf(ask, said(axon, "Booked the hotel."))
        val id = ask.id.toString()
        assertNull(summaryOf(messages, sumUp.copy(anchorId = id).after(first.copy(anchorId = id))))

        // A later part that ends Rex's turn replaces the old outcome.
        val resumed = RoomRoundRecord(anchorId = "a", outcomes = listOf(RoomMemberOutcome(rex.toString(), "spoke")))
        assertEquals(listOf("spoke", "spoke"), resumed.after(merged).outcomes.map { it.outcome })
    }

    @Test
    fun `an old saved record without time or receipts still decodes`() {
        val config = RoomConfig.decode("""{"lastRound":{"anchorId":"a","outcomes":[{"member":"m","outcome":"spoke"}],"costUsd":0.01,"endedAtMs":5}}""")
        val record = config.lastRound!!
        assertEquals(0L, record.workedMs)
        assertTrue(record.receipts.isEmpty())
    }
}
