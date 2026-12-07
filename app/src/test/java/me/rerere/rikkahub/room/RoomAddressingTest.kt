package me.rerere.rikkahub.room

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * Who is being talked to (rooms that talk like people, N1): "@first name", the router's reading of
 * a message without an @, thank-yous, the host's cue, and the cut that stops a member writing as
 * another. Who then answers in what order is [RoomInTurnTest]'s.
 */
class RoomAddressingTest {

    private val marianne = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001")
    private val leonie = Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002")
    private val vera = Uuid.parse("cccccccc-0000-0000-0000-000000000003")
    private val members = listOf(marianne, leonie, vera)
    private val names = mapOf(marianne to "Marianne", leonie to "Leonie Whitfield", vera to "Vera")

    private fun input(text: String, voices: Map<Uuid, RoomVoice> = emptyMap(), routed: RoomAddressing? = null) = WaveInput(
        text = text,
        members = members,
        hostId = marianne,
        names = names,
        ownerName = "Sam",
        voiceOf = { voices[it] ?: RoomVoice.NORMAL },
        addressing = routed,
    )

    private fun plan(text: String, voices: Map<Uuid, RoomVoice> = emptyMap(), routed: RoomAddressing? = null) =
        RoomInTurn.plan(input(text, voices, routed))

    private fun RoomTurnPlan.wakes() = (this as RoomTurnPlan.Turns).wakes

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
    fun `a message the router reads as for each of them is answered by everyone, like @everyone`() {
        val wakes = plan("you guys up?", routed = RoomAddressing(everyone = true)).wakes()
        assertEquals(members, wakes.map { it.member })
        assertEquals(setOf(WakeReason.EVERYONE), wakes.map { it.reason }.toSet())
    }

    @Test
    fun `without the router a group word is no hard rule, and the host answers first`() {
        val wakes = plan("you guys up?").wakes()
        assertEquals(members, wakes.map { it.member })
        assertEquals(listOf(WakeReason.HOST, WakeReason.CHIME, WakeReason.CHIME), wakes.map { it.reason })
    }

    // ---- thank-yous ----

    @Test
    fun `a thank-you with a bare or misspelled name hearts that member`() {
        assertEquals(RoomTurnPlan.Ack(listOf(leonie)), plan("thanks Leonie"))
        assertEquals(RoomTurnPlan.Ack(listOf(leonie)), plan("thank you, Leoni!"))
        assertEquals(RoomTurnPlan.Ack(listOf(vera)), plan("thanks @Vera"))
        assertEquals(RoomTurnPlan.Ack(listOf(leonie)), plan("thanks Leonie Whitfield"))
    }

    @Test
    fun `a thank-you to the group is a thank-you, a hello to it is not`() {
        assertTrue(plan("thanks everyone") is RoomTurnPlan.Ack)
        assertTrue(plan("thank you guys!") is RoomTurnPlan.Ack)
        assertTrue(RoomAck.isAckOnly("ok all"))
        assertFalse("a group word alone calls them", RoomAck.isAckOnly("guys!"))
        assertFalse("a greeting to the group is answered", RoomAck.isAckOnly("hi everyone"))
        assertEquals(members, plan("hi everyone").wakes().map { it.member })
    }

    @Test
    fun `a thank-you to the group in his languages is a thank-you too`() {
        listOf("Спасибо всем", "Спасибо, ребята", "Sağ olun uşaqlar", "Teşekkürler arkadaşlar", "çox sağ olun dostlar")
            .forEach { assertTrue(it, RoomAck.isAckOnly(it)) }
        assertFalse(RoomAck.isAckOnly("Спасибо всем, а что с бюджетом?"))
        assertFalse("a group word alone calls them", RoomAck.isAckOnly("Ребята!"))
        assertFalse("a hello to the group is answered", RoomAck.isAckOnly("Всем привет"))
    }

    // ---- the router's reading ----

    private fun owner(text: String) = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text(text)))

    private fun member(id: Uuid, text: String) =
        UIMessage(role = MessageRole.ASSISTANT, parts = if (text.isEmpty()) emptyList() else listOf(UIMessagePart.Text(text)), speakerId = id)

    @Test
    fun `the member the router reads answers first, then the others may add theirs`() {
        // "haha really?" right after Leonie spoke: the router says it is for her.
        val wakes = plan("haha really?", routed = RoomAddressing(named = listOf(leonie))).wakes()
        assertEquals(RoomWake(leonie, isLast = false, reason = WakeReason.MENTIONED), wakes.first())
        assertEquals(listOf(marianne, vera), wakes.drop(1).map { it.member })
        assertTrue("each may stay quiet", wakes.drop(1).all { it.reason == WakeReason.CHIME && it.reason.offersPass })
    }

    @Test
    fun `an @name is a hard rule the router never overrides, and keeps the others out`() {
        val input = input("@Vera and then?", routed = null)
        assertTrue(RoomRouter.hardRule(input))
        assertFalse(RoomRouter.decides(input))
        assertEquals(listOf(RoomWake(vera, isLast = false, reason = WakeReason.MENTIONED)), plan("@Vera and then?").wakes())
    }

    @Test
    fun `nobody in particular - the host answers first and the others may add theirs`() {
        val wakes = plan("and then?", routed = RoomRouter.EVERYONE_MAY_ANSWER).wakes()
        assertEquals(RoomWake(marianne, isLast = false, reason = WakeReason.HOST, othersDue = true), wakes.first())
        assertEquals(listOf(leonie, vera), wakes.drop(1).map { it.member })
        assertEquals(setOf(WakeReason.CHIME), wakes.drop(1).map { it.reason }.toSet())
        val quiet = plan("and then?", voices = mapOf(leonie to RoomVoice.NAMED_ONLY), routed = RoomRouter.EVERYONE_MAY_ANSWER).wakes()
        assertEquals("only-when-named stays out", listOf(marianne, vera), quiet.map { it.member })
    }

    @Test
    fun `a hello the router reads gets something back from every voiced member, in any room`() {
        val wakes = plan("hey", routed = RoomAddressing(greeting = true)).wakes()
        assertEquals(members, wakes.map { it.member })
        assertTrue(wakes.all { it.greeting && it.reason == WakeReason.WAVE })
        val named = plan("hey Vera", routed = RoomAddressing(named = listOf(vera), greeting = true)).wakes()
        assertEquals("a hello to one member is hers first", RoomWake(vera, isLast = false, reason = WakeReason.MENTIONED), named.first())
    }

    @Test
    fun `an ok after a question answers it, and goes to whoever asked`() {
        val messages = listOf(owner("find us a hotel"), member(leonie, "Found one in Gabala. Shall I book it?"))
        assertEquals(leonie to "Found one in Gabala. Shall I book it?", RoomInTurn.lastAgent(messages, marianne))
        assertEquals(
            RoomTurnPlan.Turns(listOf(RoomWake(leonie, isLast = false, reason = WakeReason.REPLY))),
            RoomInTurn.plan(input("ok").copy(lastAgent = RoomInTurn.lastAgent(messages, marianne))),
        )
        assertTrue("an ok is never routed", RoomInTurn.ackOnly(input("ok")))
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

    // ---- the host's cue and the shared rules ----

    @Test
    fun `the host is never told nobody was named, is no lead, and never speaks for the others`() {
        // Others due after it: only then may it leave his message to the one it is for (N2).
        val text = RoomPreamble.cue(RoomCue(WakeReason.HOST, ownerName = "Sam", leadName = "Marianne", othersDue = true))
        assertFalse(text, text.contains("nobody was named"))
        assertFalse(text, text.contains("as the lead"))
        assertTrue(text, text.contains("The others here answer for themselves, so never answer or speak for any of them."))
        assertTrue(text, text.contains("If Sam's message is clearly meant for one of them, call room_pass, write nothing and leave it to them."))
        assertFalse("a host may stay quiet only with others due (RoomWake.passOffered)", WakeReason.HOST.offersPass)
        val card = listOf(RoomMemberCard(marianne, "Marianne", isLead = true), RoomMemberCard(leonie, "Leonie Whitfield"))
        val rules = RoomPreamble.build(self = leonie, roster = card, ownerName = "Sam")
        assertFalse(rules, rules.contains("A name without @ is just a mention"))
        assertTrue(rules, rules.contains("write @Name and the question in the same sentence; their name alone works too."))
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
