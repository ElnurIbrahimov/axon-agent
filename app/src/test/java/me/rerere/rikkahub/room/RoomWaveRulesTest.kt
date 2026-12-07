package me.rerere.rikkahub.room

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/** The free rules of a room: acks, copies, hand-offs, who answers, what a turn becomes. */
class RoomWaveRulesTest {

    private val marianne = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001")
    private val rex = Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002")
    private val juno = Uuid.parse("cccccccc-0000-0000-0000-000000000003")
    private val names = mapOf(marianne to "Marianne", rex to "Rex", juno to "Juno")
    private val roster = listOf(marianne, rex, juno)

    // ---- acks ----

    @Test
    fun `thanks in four languages and emoji are acks`() {
        listOf(
            "thanks!", "ok 👍", "Thank you so much", "çox sağ ol 🙏", "cox sag ol", "спасибо большое", "teşekkürler",
            "👍", ":)", "haha nice", "okkk", "thanks @Rex",
        ).forEach { assertTrue(it, RoomAck.isAckOnly(it, rosterNames = names.values, ownerName = "Sam")) }
    }

    @Test
    fun `questions, numbers, links, real words and a bare mention are not acks`() {
        listOf(
            "ok?", "ok 5pm", "thanks, see https://x.y", "yes", "go", "continue", "why", "@Rex", "ok, book it",
            "thanks, and the hotel?",
        ).forEach { assertFalse(it, RoomAck.isAckOnly(it, rosterNames = names.values, ownerName = "Sam")) }
        assertFalse(RoomAck.isAckOnly("ok", hasAttachments = true))
    }

    // ---- emoji ----

    @Test
    fun `emoji clusters count as one each`() {
        assertEquals(listOf("👍🏽"), EmojiText.onlyEmoji("👍🏽"))
        assertEquals(2, EmojiText.onlyEmoji("👨‍👩‍👧 🇦🇿")?.size)
        assertNull(EmojiText.onlyEmoji("👍 ok"))
        assertEquals("👍", EmojiText.plain("👍🏽"))
    }

    // ---- near-copies ----

    @Test
    fun `a near-copy is a duplicate, a different number or a negation is not`() {
        assertTrue(RoomSimilarity.isNearDuplicate("Qafqaz Riviera is the best pick, right on the lake.", "Qafqaz Riviera is the best pick, it is right on the lake."))
        assertFalse(RoomSimilarity.isNearDuplicate("It is 5 km from the centre.", "It is 50 km from the centre."))
        assertFalse(RoomSimilarity.isNearDuplicate("The museum is open on Monday.", "The museum is not open on Monday."))
        assertFalse(RoomSimilarity.isNearDuplicate("Take the bus, it is cheaper.", "Drive, you will want the car there."))
        assertTrue(RoomSimilarity.isNearDuplicate("Музей открыт в понедельник с девяти.", "Музей открыт в понедельник с девяти утра."))
    }

    // ---- hand-offs ----

    private fun hop(text: String, speaker: Uuid = marianne) = RoomHop.detect(text, speaker, roster, names, "Sam")

    @Test
    fun `a request or a question to a colleague is a hand-off`() {
        assertEquals(rex, (hop("Opens at 9. @Rex can you check Sundays?") as HopDetection.Hop).target)
        assertEquals(juno, (hop("@Juno, your take on the hotel") as HopDetection.Hop).target)
        assertEquals(rex, (hop("Agreed. @Rex what do you think about the bus") as HopDetection.Hop).target)
    }

    @Test
    fun `a passing mention, thanks and agreement never hand off`() {
        assertEquals(HopDetection.None, hop("As @Rex said, 9am."))
        assertEquals(HopDetection.None, hop("thanks @Rex"))
        assertEquals(HopDetection.None, hop("+1 @Rex"))
        assertEquals(HopDetection.None, hop("I'll ask myself, @Marianne can you?", speaker = marianne))
        assertEquals(HopDetection.None, hop("```\n@Rex check this\n```"))
    }

    @Test
    fun `a name told about, not asked, hands off to nobody - a request word inside another word asks nothing`() {
        // "check" inside "checked", "take" inside "takes" and "mistake" used to wake Rex.
        listOf("Rex checked the times.", "Rex made a mistake.", "Rex takes the train.").forEach {
            assertEquals(it, HopDetection.None, hop(it))
        }
        assertEquals("an @name mid-sentence without a question", HopDetection.None, hop("I think @Rex should check the dates."))
        // What still asks: a question mark in the name's sentence, an @Name opening its sentence,
        // or a comma right after a bare name.
        assertEquals(rex, (hop("Rex, check the times.") as HopDetection.Hop).target)
        assertEquals(rex, (hop("Which train, Rex?") as HopDetection.Hop).target)
        assertEquals(rex, (hop("Fine. @Rex check the times.") as HopDetection.Hop).target)
    }

    @Test
    fun `asking the owner waits for the owner`() {
        assertTrue(hop("@Sam should I book it?") is HopDetection.NeedsOwner)
    }

    @Test
    fun `the guard allows three hops, one round trip per pair, no repeats`() {
        val guard = RoomHopGuard(budget = 3)
        assertTrue(guard.admit(marianne, rex, "check sundays?", emptySet()))
        guard.spend(marianne, rex, "check sundays?")
        assertTrue(guard.admit(rex, marianne, "and saturdays?", emptySet()))
        guard.spend(rex, marianne, "and saturdays?")
        assertTrue(guard.pairUsedUp(marianne, rex))
        assertFalse("third trip between the same two", guard.admit(marianne, rex, "and fridays?", emptySet()))
        assertFalse("same request again", guard.admit(juno, rex, "check sundays?", emptySet()))
        assertFalse("busy member", guard.admit(juno, rex, "anything new?", setOf(rex)))
        guard.spend(juno, marianne, "x")
        assertTrue(guard.exhausted)
    }

    @Test
    fun `let them continue extends the round's guard, so a repeated request stays refused`() {
        val guards = ContinueGuards()
        val conversation = Uuid.random()
        val round = RoomHopGuard(budget = 3)
        round.spend(marianne, rex, "check sundays?")
        round.spend(rex, marianne, "and saturdays?")
        round.spend(juno, rex, "anything new?")
        guards.keep(conversation, round)

        val continued = guards.guardFor(conversation, continuing = true)

        assertFalse("three more hops", continued.exhausted)
        assertTrue("the pair may talk again", continued.admit(marianne, rex, "and fridays?", emptySet()))
        assertFalse("the same request is still refused", continued.admit(juno, rex, "check sundays?", emptySet()))
        assertFalse("a new message starts fresh", guards.guardFor(conversation, continuing = false).exhausted)
    }

    // ---- who answers ----

    private fun plan(text: String, vararg extra: Pair<String, Any?>): RoomTurnPlan {
        var input = WaveInput(text = text, members = roster, hostId = marianne, names = names, ownerName = "Sam")
        extra.forEach { (key, value) ->
            input = when (key) {
                "voices" -> @Suppress("UNCHECKED_CAST") input.copy(voiceOf = { id -> (value as Map<Uuid, RoomVoice>)[id] ?: RoomVoice.NORMAL })
                "cap" -> input.copy(capReached = value as Boolean)
                "replyTo" -> input.copy(replyTo = value as Uuid)
                "lastAgent" -> @Suppress("UNCHECKED_CAST") input.copy(lastAgent = value as Pair<Uuid, String>)
                else -> input
            }
        }
        return RoomInTurn.plan(input)
    }

    private fun RoomTurnPlan.members() = (this as RoomTurnPlan.Turns).wakes.map { it.member }
    private fun RoomTurnPlan.reasons() = (this as RoomTurnPlan.Turns).wakes.map { it.reason }

    @Test
    fun `an unaddressed message gets everyone in turn except members who speak only when named`() {
        assertEquals(roster, plan("Where should we stay?").members())
        assertEquals(listOf(WakeReason.HOST, WakeReason.CHIME, WakeReason.CHIME), plan("Where should we stay?").reasons())
        assertEquals(listOf(marianne, rex), plan("Where?", "voices" to mapOf(juno to RoomVoice.NAMED_ONLY)).members())
    }

    @Test
    fun `names, everyone, reply-to and the budget pick who answers`() {
        assertEquals(listOf(rex), plan("@Rex check it").members())
        assertEquals(listOf(rex, juno), plan("@Rex @Juno compare").members())
        assertEquals(setOf(WakeReason.EVERYONE), plan("@everyone vote").reasons().toSet())
        assertEquals(roster, plan("@everyone vote", "voices" to mapOf(juno to RoomVoice.NAMED_ONLY)).members())
        assertEquals(listOf(juno), plan("why?", "replyTo" to juno).members())
        assertEquals(listOf(marianne), plan("Where?", "cap" to true).members())
        assertEquals(listOf(rex), plan("@Rex @Juno compare", "cap" to true).members())
    }

    @Test
    fun `over the daily cap a reply and everyone wake one member, not the room`() {
        assertEquals(listOf(marianne), plan("@everyone vote", "cap" to true).members())
        assertEquals(listOf(juno), plan("@Rex what do you think?", "replyTo" to juno, "cap" to true).members())
        assertEquals(listOf(juno, rex), plan("@Rex what do you think?", "replyTo" to juno).members())
    }

    @Test
    fun `thanks wakes nobody, but ok to a question is an answer`() {
        assertEquals(RoomTurnPlan.Ack(listOf(rex)), plan("thanks!", "lastAgent" to (rex to "Done.")))
        assertEquals(listOf(rex), plan("ok", "lastAgent" to (rex to "Shall I book it?")).members())
    }

    // ---- what a finished turn becomes ----

    private fun decide(text: String, reason: WakeReason = WakeReason.WAVE, committed: List<CommittedReply> = emptyList(), tools: Boolean = false) =
        RoomCommit.decide(text, tools, RoomWake(juno, false, reason), "Juno", names, committed)

    @Test
    fun `pass, an older raised hand, reaction, near-copy and answer`() {
        assertEquals(CommitDecision.Silent, decide("PASS"))
        assertEquals("a held-back line is a plain pass", CommitDecision.Silent, decide("PASS: museum is closed Mondays"))
        assertEquals(CommitDecision.React(null, "😂", "react"), decide("REACT 😂"))
        assertEquals(CommitDecision.React(null, "🔥", "react"), decide("🔥"))
        assertEquals(CommitDecision.React(null, RoomCommit.AGREE_EMOJI, "agree"), decide("agreed"))
        val earlier = CommittedReply(rex, Uuid.parse("dddddddd-0000-0000-0000-000000000004"), "Qafqaz Riviera is the best pick, right on the lake.")
        assertEquals(
            CommitDecision.Duplicate(earlier.messageId),
            decide("Qafqaz Riviera is the best pick, it is right on the lake.", committed = listOf(earlier)),
        )
        assertEquals(CommitDecision.Post, decide("Gabala Garden is cheaper and quieter."))
        assertEquals("tool work always posts", CommitDecision.Post, decide("PASS", tools = true))
        assertEquals("an addressed member's Pass. is an answer", CommitDecision.Post, decide("Pass.", WakeReason.MENTIONED))
    }

    // ---- settings ----

    @Test
    fun `room settings default to everyone, a fifty cent day for work (double for a chat) and agent talk on`() {
        val config = RoomConfig()
        assertTrue(config.parallel)
        assertTrue(config.agentTalk)
        assertEquals(0.50, config.copy(kind = RoomKind.WORK).capUsd!!, 0.0001)
        assertEquals(1.0, config.capUsd!!, 0.0001)
        assertEquals(RoomVoice.NORMAL, config.voiceOf(rex))
        assertNull(config.copy(dailyCapUsd = 0.0).capUsd)
        val withVoice = config.copy(voices = mapOf(rex.toString() to RoomVoice.QUIET), dailyCapUsd = 0.0)
        assertEquals(withVoice, RoomConfig.decode(RoomConfig.encode(withVoice)))
        assertEquals(RoomConfig(), RoomConfig.decode("{}"))
    }
}
