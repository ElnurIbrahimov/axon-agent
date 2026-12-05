package me.rerere.rikkahub.room

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * Who is being talked to (rooms that talk like people, N1): names without the full "@Name"
 * everywhere, the whole group, a follow-up to whoever he was just talking to, thank-yous, the
 * host's cue, a lead that stays quiet, and the cut that stops a member writing as another.
 */
class RoomAddressingTest {

    private val marianne = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001")
    private val leonie = Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002")
    private val vera = Uuid.parse("cccccccc-0000-0000-0000-000000000003")
    private val members = listOf(marianne, leonie, vera)
    private val names = mapOf(marianne to "Marianne", leonie to "Leonie Whitfield", vera to "Vera")

    private fun input(text: String, followUp: Uuid? = null, voices: Map<Uuid, RoomVoice> = emptyMap()) = WaveInput(
        text = text,
        members = members,
        hostId = marianne,
        names = names,
        ownerName = "Sam",
        voiceOf = { voices[it] ?: RoomVoice.NORMAL },
        leadFirst = true,
        followUp = followUp,
    )

    private fun plan(text: String, followUp: Uuid? = null, voices: Map<Uuid, RoomVoice> = emptyMap()) =
        RoomWavePlanner.plan(input(text, followUp, voices))

    private fun WavePlan.wake() = this as WavePlan.Wake

    // ---- "@first name" ----

    @Test
    fun `an @ with a first name asks that member`() {
        assertEquals(listOf(leonie), RoomMention.parse("@Leonie what do you think?", members, names))
        assertEquals(listOf(leonie), RoomMention.parse("@leonie, back me up", members, names))
        assertEquals("the full name still wins", listOf(leonie), RoomMention.parse("@Leonie Whitfield hi", members, names))
        val mention = RoomMention.mentions("ok @Leonie!", members, names).single()
        assertEquals("ok ".length, mention.start)
        assertEquals("ok @Leonie".length, mention.end)
    }

    @Test
    fun `an @ first name two members share asks neither`() {
        val anna = Uuid.parse("dddddddd-0000-0000-0000-000000000004")
        val annaLee = Uuid.parse("eeeeeeee-0000-0000-0000-000000000005")
        val two = mapOf(anna to "Anna Smith", annaLee to "Anna Lee")
        assertTrue(RoomMention.parse("@Anna hi", listOf(anna, annaLee), two).isEmpty())
        assertEquals(listOf(annaLee), RoomMention.parse("@Anna Lee hi", listOf(anna, annaLee), two))
    }

    // ---- the whole group ----

    @Test
    fun `you guys, you two, both of you and good night everyone talk to the whole group`() {
        listOf(
            "what do you guys think?", "you two are hilarious", "both of you, listen", "I miss all of you",
            "good night everyone", "Everyone, quick question about tomorrow", "Morning guys, what's the plan",
            "y'all up?", "are you both free on Sunday", "what do you think, guys?",
        ).forEach { assertTrue(it, RoomVocative.toEveryone(it)) }
    }

    @Test
    fun `a group word that only talks about people is not a call`() {
        listOf(
            "I was out with the guys last night", "hey", "what should we cook tonight", "Leonie what do you think",
            "the guys at work said hi",
        ).forEach { assertFalse(it, RoomVocative.toEveryone(it)) }
    }

    @Test
    fun `a message to the whole group is answered by everyone, like @everyone`() {
        val wake = plan("you guys up?").wake()
        assertEquals(members, wake.wakes.map { it.member })
        assertEquals(setOf(WakeReason.EVERYONE), wake.wakes.map { it.reason }.toSet())
        assertTrue(wake.chimes.isEmpty())
    }

    // ---- thank-yous ----

    @Test
    fun `a thank-you with a bare or misspelled name hearts that member`() {
        assertEquals(WavePlan.Ack(listOf(leonie)), plan("thanks Leonie"))
        assertEquals(WavePlan.Ack(listOf(leonie)), plan("thank you, Leoni!"))
        assertEquals(WavePlan.Ack(listOf(vera)), plan("thanks @Vera"))
        assertEquals(WavePlan.Ack(listOf(leonie)), plan("thanks Leonie Whitfield"))
    }

    @Test
    fun `a thank-you to the group is a thank-you, a hello to it is not`() {
        assertTrue(plan("thanks everyone") is WavePlan.Ack)
        assertTrue(plan("thank you guys!") is WavePlan.Ack)
        assertTrue(RoomAck.isAckOnly("ok all"))
        assertFalse("a group word alone calls them", RoomAck.isAckOnly("guys!"))
        assertFalse("a greeting to the group is answered", RoomAck.isAckOnly("hi everyone"))
        assertEquals(members, plan("hi everyone").wake().wakes.map { it.member })
    }

    @Test
    fun `a thank-you to the group in his languages is a thank-you too`() {
        listOf("Спасибо всем", "Спасибо, ребята", "Sağ olun uşaqlar", "Teşekkürler arkadaşlar", "çox sağ olun dostlar")
            .forEach { assertTrue(it, RoomAck.isAckOnly(it)) }
        assertFalse(RoomAck.isAckOnly("Спасибо всем, а что с бюджетом?"))
        assertFalse("a group word alone calls them", RoomAck.isAckOnly("Ребята!"))
        assertFalse("a hello to the group is answered", RoomAck.isAckOnly("Всем привет"))
    }

    // ---- follow-ups ----

    private fun owner(text: String, replyTo: Uuid? = null, whisperTo: Uuid? = null) = UIMessage(
        role = MessageRole.USER,
        parts = listOf(UIMessagePart.Text(text)),
        annotations = listOfNotNull(
            replyTo?.let { UIMessageAnnotation.RoomTurn(reason = RoomProjection.REPLY_REASON, addressedBy = it.toString()) },
            whisperTo?.let { UIMessageAnnotation.RoomTurn(reason = RoomProjection.WHISPER_REASON, addressedBy = it.toString()) },
        ),
    )

    private fun member(id: Uuid, text: String) =
        UIMessage(role = MessageRole.ASSISTANT, parts = if (text.isEmpty()) emptyList() else listOf(UIMessagePart.Text(text)), speakerId = id)

    private fun app(text: String) = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text(text)), appOrigin = "sub_agent")

    private fun followUp(vararg before: UIMessage, roster: List<Uuid> = members) =
        RoomFollowUp.target(before.toList(), roster, marianne, names, "Sam")

    @Test
    fun `a follow-up goes to the member he was just talking to`() {
        assertEquals(leonie, followUp(owner("hey"), member(marianne, "Hey!"), owner("Leoni?"), member(leonie, "I'm here!")))
        assertEquals("she answered alone", leonie, followUp(owner("how was it"), member(leonie, "Long day.")))
        assertEquals("he swiped to reply to her", vera, followUp(owner("which one?", replyTo = vera), member(vera, "The blue one.")))
    }

    @Test
    fun `a follow-up right after he named her, before she answered, is still hers`() {
        assertEquals(leonie, followUp(member(marianne, "Hey!"), owner("Leonie?")))
    }

    @Test
    fun `a bare ok or haha in between is looked past`() {
        assertEquals(leonie, followUp(owner("Leoni?"), member(leonie, "Watching a movie"), owner("haha")))
        assertEquals(leonie, followUp(owner("Leoni?"), member(leonie, "Watching a movie"), owner("ok"), owner("lol")))
    }

    @Test
    fun `two members, the group, a whisper or anything else since means no one person`() {
        assertNull(followUp(owner("hey"), member(marianne, "Hey!"), member(leonie, "Hi Sam")))
        assertNull(followUp(owner("you guys up?"), member(leonie, "Yes")))
        assertNull(followUp(owner("psst", whisperTo = leonie), member(leonie, "ok")))
        assertNull(followUp(owner("Leoni?"), member(leonie, "Here"), app("Result: three hotels")))
        assertNull("he wrote to nobody and nobody answered yet", followUp(member(leonie, "Night!"), owner("hello")))
        assertNull("nothing before it", followUp())
        assertNull("she left the room", followUp(owner("Leoni?"), member(leonie, "Here"), roster = listOf(marianne, vera)))
    }

    @Test
    fun `a pass leaves no trace in who he was talking to`() {
        assertEquals(leonie, followUp(owner("Leoni?"), member(leonie, "Here"), member(vera, "")))
    }

    @Test
    fun `the planner sends a follow-up to that member alone`() {
        val wake = plan("haha really?", followUp = leonie).wake()
        assertEquals(listOf(RoomWake(leonie, isLast = false, reason = WakeReason.REPLY)), wake.wakes)
        assertTrue("a follow-up is for her, like a reply", wake.chimes.isEmpty())
    }

    @Test
    fun `a name, the group or a thank-you beats the follow-up, and only-when-named stays so`() {
        assertEquals(listOf(vera), plan("Vera?", followUp = leonie).wake().wakes.map { it.member })
        assertEquals(members, plan("you guys?", followUp = leonie).wake().wakes.map { it.member })
        assertTrue(plan("thanks!", followUp = leonie) is WavePlan.Ack)
        val quiet = plan("and then?", followUp = leonie, voices = mapOf(leonie to RoomVoice.NAMED_ONLY)).wake()
        assertEquals(listOf(marianne), quiet.wakes.map { it.member })
        assertEquals("no follow-up: the host leads", WakeReason.HOST, plan("and then?").wake().wakes.single().reason)
    }

    // ---- members asking each other by name ----

    private fun hop(text: String, speaker: Uuid = marianne) = RoomHop.detect(text, speaker, members, names, "Sam")

    @Test
    fun `a member asks another by bare name or first name`() {
        assertEquals(leonie, (hop("Leonie, back me up here") as HopDetection.Hop).target)
        assertEquals(vera, (hop("No idea. What do you think, Vera?") as HopDetection.Hop).target)
        assertEquals(leonie, (hop("Leoni? You were there.") as HopDetection.Hop).target)
        assertEquals(leonie, (hop("@Leonie can you check the dates?") as HopDetection.Hop).target)
        assertEquals(marianne, (hop("Marianne, you're unbelievable 😂", speaker = leonie) as HopDetection.Hop).target)
    }

    @Test
    fun `talking about a member by name is not asking her`() {
        listOf(
            "As Leonie said, 9am.", "Thanks Leonie!", "Leonie makes a good point.", "I agree with Leonie.",
            "Leonie's idea is good, can you check the dates?", "Leonie is right, it's late.",
        ).forEach { assertEquals(it, HopDetection.None, hop(it)) }
        assertEquals("naming yourself", HopDetection.None, hop("Marianne, that's me?"))
    }

    @Test
    fun `a common word in a member's reply hands off to nobody`() {
        val penny = Uuid.parse("dddddddd-0000-0000-0000-000000000004")
        val hale = Uuid.parse("eeeeeeee-0000-0000-0000-000000000005")
        val board = mapOf(penny to "Penny", hale to "Hale")
        listOf("Do you have the numbers?", "Do you have numbers?").forEach {
            assertEquals(it, HopDetection.None, RoomHop.detect(it, penny, board.keys.toList(), board, "Sam"))
        }
    }

    // ---- take-turns rooms ----

    private fun turns(text: String) = RoomScheduler.plan(text, RoomMode.MENTION, marianne, listOf(leonie, vera), names)

    @Test
    fun `a take-turns room hears a bare name and the whole group too`() {
        assertEquals(listOf(leonie to WakeReason.MENTIONED), turns("Leoni?").map { it.member to it.reason })
        assertEquals(listOf(vera), turns("@Vera hi").map { it.member })
        assertEquals(members, turns("good night you guys").map { it.member })
        assertEquals(listOf(marianne), turns("what should we cook").map { it.member })
    }

    @Test
    fun `in a take-turns room a member hands on by bare name`() {
        val wake = RoomScheduler.addressedBy(
            speakerReply = "I'd say the lake. Leonie, what do you think?",
            mode = RoomMode.MENTION,
            speaker = marianne,
            host = marianne,
            participants = listOf(leonie, vera),
            names = names,
            alreadySpoken = listOf(marianne),
        )
        assertEquals(leonie, wake?.member)
        assertEquals(WakeReason.ADDRESSED, wake?.reason)
        assertNull(
            RoomScheduler.addressedBy(
                speakerReply = "As Leonie said, the lake.",
                mode = RoomMode.MENTION,
                speaker = marianne,
                host = marianne,
                participants = listOf(leonie, vera),
                names = names,
                alreadySpoken = listOf(marianne),
            ),
        )
    }

    // ---- the host's cue and the shared rules ----

    @Test
    fun `the host is never told nobody was named, is no lead, and never speaks for the others`() {
        // Others due after it: only then may it leave his message to the one it is for (N2).
        val text = RoomPreamble.cue(RoomCue(WakeReason.HOST, ownerName = "Sam", leadName = "Marianne", othersDue = true))
        assertFalse(text, text.contains("nobody was named"))
        assertFalse(text, text.contains("as the lead"))
        assertTrue(text, text.contains("The others here answer for themselves, so never answer or speak for any of them."))
        assertTrue(text, text.contains("If Sam's message is clearly meant for one of them, answer only PASS and leave it to them."))
        assertFalse("a host is offered PASS only with others due (RoomWake.passOffered)", WakeReason.HOST.offersPass)
        val card = listOf(RoomMemberCard(marianne, "Marianne", isLead = true), RoomMemberCard(leonie, "Leonie Whitfield"))
        listOf(false, true).forEach { wave ->
            val rules = RoomPreamble.build(self = leonie, roster = card, ownerName = "Sam", mode = RoomMode.MENTION, wave = wave)
            assertFalse(rules, rules.contains("A name without @ is just a mention"))
            assertTrue(rules, rules.contains("write @Name and the question in the same sentence; their name alone works too."))
        }
    }

    // ---- a lead that stays quiet ----

    private val waiting = listOf(
        RoomWake(vera, isLast = false, reason = WakeReason.MENTIONED, addressedBy = marianne),
        RoomWake(leonie, isLast = false, reason = WakeReason.CHIME, addressedBy = marianne),
    )

    private fun led(outcome: TurnOutcome, reason: WakeReason = WakeReason.HOST) =
        MemberTurnResult(marianne, RoomWake(marianne, isLast = false, reason = reason), outcome)

    @Test
    fun `a lead that passes or only reacts hands the lead on to who is due to speak`() {
        listOf(TurnOutcome.Passed, TurnOutcome.Reacted).forEach { outcome ->
            val next = RoomLeadFirst.after(marianne, led(outcome), waiting, null) as RoomLeadFirst.Next.NewLead
            assertEquals(outcome.toString(), RoomWake(vera, isLast = false, reason = WakeReason.MENTIONED), next.run.wake)
            assertEquals(outcome.toString(), listOf(leonie), next.rest.map { it.member })
        }
        val chimeOnly = RoomLeadFirst.after(marianne, led(TurnOutcome.Passed), waiting.drop(1), null) as RoomLeadFirst.Next.NewLead
        assertEquals("a chime-in who leads is first to reply", RoomWake(leonie, isLast = false, reason = WakeReason.HOST), chimeOnly.run.wake)
    }

    @Test
    fun `a lead that raises a hand hands the lead on too`() {
        val hand = TurnOutcome.RaisedHand("Vera knows this better")
        val next = RoomLeadFirst.after(marianne, led(hand), waiting, null) as RoomLeadFirst.Next.NewLead
        assertEquals(RoomWake(vera, isLast = false, reason = WakeReason.MENTIONED), next.run.wake)
        assertEquals(listOf(leonie), next.rest.map { it.member })
        val chimeOnly = RoomLeadFirst.after(marianne, led(hand), waiting.drop(1), null) as RoomLeadFirst.Next.NewLead
        assertEquals("a stand-in lead", RoomWake(leonie, isLast = false, reason = WakeReason.HOST), chimeOnly.run.wake)
        assertEquals("only X can make its case", RoomLeadFirst.Next.Done, RoomLeadFirst.after(marianne, led(hand, WakeReason.HEAR_OUT), waiting, null))
    }

    @Test
    fun `a stopped or parked lead, or a dissenter who will not make the case, still ends it`() {
        listOf(TurnOutcome.Stopped, TurnOutcome.Parked).forEach { outcome ->
            assertEquals(outcome.toString(), RoomLeadFirst.Next.Done, RoomLeadFirst.after(marianne, led(outcome), waiting, null))
        }
        assertEquals(RoomLeadFirst.Next.Done, RoomLeadFirst.after(marianne, led(TurnOutcome.Passed, WakeReason.HEAR_OUT), waiting, null))
        assertEquals("nobody waiting", RoomLeadFirst.Next.Done, RoomLeadFirst.after(marianne, led(TurnOutcome.Passed), emptyList(), null))
    }

    // ---- writing as someone else ----

    private fun cut(spec: RoomSpeakerCutSpec, text: String): Pair<String, Boolean> {
        val cut = RoomSpeakerCut(spec)
        val shown = cut.feed(text) + cut.flush()
        return shown to cut.cut
    }

    @Test
    fun `a member writing a line as another by first name is cut`() {
        val spec = RoomSpeakerCutSpec(self = "Marianne", others = listOf("Leonie Whitfield", "Vera"), owner = "Sam Hale")
        assertEquals("Sure.\n" to true, cut(spec, "Sure.\nLeonie: no way"))
        assertEquals("Sure.\n" to true, cut(spec, "Sure.\nSam: ok"))
        assertEquals("Leonie's right.\n" to false, cut(spec, "Leonie's right.\n"))
    }

    @Test
    fun `its own first-name label is stripped, also when a colleague shares the first name`() {
        val own = RoomSpeakerCutSpec(self = "Leonie Whitfield", others = listOf("Marianne"), owner = "Sam")
        assertEquals("hi" to false, cut(own, "Leonie: hi"))
        val twin = RoomSpeakerCutSpec(self = "Anna Smith", others = listOf("Anna Lee"), owner = "Sam")
        assertEquals("hi" to false, cut(twin, "Anna: hi"))
    }
}
