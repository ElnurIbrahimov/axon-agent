package me.rerere.rikkahub.room

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/** N4: a chat room's members take their own turns, one after another, and talk to each other. */
class RoomNaturalTurnsTest {

    private val marianne = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001")
    private val leonie = Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002")
    private val vera = Uuid.parse("cccccccc-0000-0000-0000-000000000003")
    private val names = mapOf(marianne to "Marianne", leonie to "Leonie", vera to "Vera")

    // ---- greetings and goodbyes ----

    @Test
    fun `a thank-you with a goodbye is no plain thank-you, so it is answered`() {
        assertFalse(RoomAck.isAckOnly("Спасибо, пока"))
        assertFalse(RoomAck.isAckOnly("Sağ ol, hələlik"))
        assertTrue(RoomAck.startsWithGreeting("good night all"))
    }

    // ---- who answers ----

    private fun input(text: String, routed: RoomAddressing? = null, members: List<Uuid> = listOf(marianne, leonie)) =
        WaveInput(text = text, members = members, hostId = marianne, names = names, ownerName = "Sam", addressing = routed)

    private fun wakes(input: WaveInput) = (RoomInTurn.plan(input) as RoomTurnPlan.Turns).wakes

    @Test
    fun `a hello the router reads gets something back from everyone in turn, and none of them is offered PASS`() {
        val hello = wakes(input("hey", routed = RoomAddressing(greeting = true)))
        assertEquals(listOf(marianne, leonie), hello.map { it.member })
        assertTrue(hello.all { it.reason == WakeReason.WAVE && it.greeting })
        val unread = wakes(input("hey"))
        assertEquals("unread, a hello is an ordinary message", WakeReason.HOST, unread.first().reason)
        assertFalse(unread.any { it.greeting })
        val plain = wakes(input("I finally finished the book.", routed = RoomRouter.EVERYONE_MAY_ANSWER))
        assertEquals(WakeReason.HOST, plain.first().reason)
        assertFalse(plain.any { it.greeting })
    }

    @Test
    fun `a goodnight the router reads is for everyone, a follow-up it reads is hers first`() {
        val night = wakes(input("good night", routed = RoomAddressing(greeting = true)))
        assertEquals(listOf(marianne, leonie), night.map { it.member })
        assertTrue(night.all { it.reason == WakeReason.WAVE })
        val more = wakes(input("which one?", routed = RoomAddressing(named = listOf(leonie))))
        assertEquals(RoomWake(leonie, isLast = false, reason = WakeReason.MENTIONED), more.first())
        assertEquals("the host may add hers, or stay quiet", listOf(WakeReason.CHIME), more.drop(1).map { it.reason })
    }

    @Test
    fun `a hello to all of them the router reads is a greeting to each`() {
        val hello = wakes(input("hi guys", routed = RoomAddressing(everyone = true, greeting = true)))
        assertEquals(listOf(marianne, leonie), hello.map { it.member })
        assertTrue(hello.all { it.reason == WakeReason.EVERYONE && it.greeting })
    }

    // ---- the cues ----

    private fun cue(
        reason: WakeReason,
        voice: RoomVoice = RoomVoice.NORMAL,
        greeting: Boolean = false,
        othersDue: Boolean = false,
        social: Boolean = true,
        note: String? = null,
    ) = RoomPreamble.cue(
        RoomCue(
            reason = reason, ownerName = "Sam", leadName = "Marianne", addressedByName = "Marianne", voice = voice,
            greeting = greeting, othersDue = othersDue, social = social, note = note, selfName = "Leonie",
        )
    )

    @Test
    fun `a member's own turn says to speak naturally, or stay quiet with room_pass as a real person would`() {
        val text = cue(WakeReason.CHIME)
        assertTrue(text, text.contains("Sam wrote to the group and Marianne replied first; now it's your turn."))
        assertTrue(text, text.contains("Say what you'd naturally say here, in your own voice and length, without repeating what was said."))
        assertTrue(text, text.contains(RoomPreamble.CHAT_QUIET))
        assertFalse("the tool, not the word", text.contains(RoomPreamble.PASS_WORD))
        assertTrue(text, text.endsWith("Stay in character as Leonie."))
    }

    @Test
    fun `on a hello nobody is asked to stay quiet, chatty and quiet ones included`() {
        listOf(
            cue(WakeReason.WAVE, greeting = true),
            cue(WakeReason.WAVE, greeting = true, voice = RoomVoice.CHATTY),
            cue(WakeReason.WAVE, greeting = true, voice = RoomVoice.QUIET),
            cue(WakeReason.EVERYONE, greeting = true),
        ).forEach { text ->
            assertFalse(text, text.contains(ROOM_PASS_TOOL))
            assertFalse(text, text.contains(RoomPreamble.PASS_WORD))
            assertFalse(text, text.contains("quiet one"))
            assertTrue(text, text.contains("say something back"))
        }
        assertTrue("a plain host turn may still leave it to the one it is for", cue(WakeReason.HOST, othersDue = true).contains(ROOM_PASS_TOOL))
    }

    @Test
    fun `chatty joins in freely, quiet speaks only with something real to say`() {
        val chatty = cue(WakeReason.CHIME, voice = RoomVoice.CHATTY)
        assertTrue(chatty, chatty.contains("jump in freely"))
        val quiet = cue(WakeReason.CHIME, voice = RoomVoice.QUIET)
        assertTrue(quiet, quiet.contains("speak only when you have something real to say"))
    }

    @Test
    fun `an older comeback or react-round turn reads as the member's own turn`() {
        listOf(WakeReason.COMEBACK, WakeReason.REACT, WakeReason.OPEN_FLOOR).forEach { reason ->
            assertEquals(reason.name, cue(WakeReason.CHIME), cue(reason))
            assertEquals(reason.name, cue(WakeReason.CHIME, social = false), cue(reason, social = false))
        }
        assertFalse(cue(WakeReason.COMEBACK, social = false, note = "Too loud.").contains("ends the exchange"))
    }

    @Test
    fun `a worker's result is handed back in the member's own words, never as board work`() {
        val social = cue(WakeReason.CONTINUED, note = RoomPreamble.WORKER_RESULT_NOTE)
        assertTrue(social, social.contains("The helper you sent off came back"))
        assertTrue(social, social.contains("(from the app, not from Sam)"))
        assertFalse(social, social.contains("board"))
        assertFalse(social, social.contains(ROOM_PASS_TOOL))
        val work = cue(WakeReason.CONTINUED, social = false, note = RoomPreamble.WORKER_RESULT_NOTE)
        assertTrue(work, work.contains("A sub-agent you dispatched finished"))
        assertTrue(work, work.contains(RoomPreamble.MUST_ANSWER))
        assertFalse(work, work.contains("board"))
        val report = cue(WakeReason.CONTINUED, social = false)
        assertTrue(report, report.contains("Something you started came back (from the app, not from Sam)."))
        assertTrue("a work room's other report may stay quiet", report.contains(RoomPreamble.QUIET))
    }

    @Test
    fun `a chat room's other app reports come back in plain words, with no board and no quiet`() {
        val social = cue(WakeReason.CONTINUED)
        assertTrue(social, social.contains("Something you started came back (from the app, not from Sam)"))
        assertFalse(social, social.contains("board"))
        assertFalse(social, social.contains(ROOM_PASS_TOOL))
    }

    @Test
    fun `a chat room's standup is a good morning, not a work report`() {
        val social = cue(WakeReason.STANDUP)
        assertTrue(social, social.contains("Say good morning to Sam your way"))
        assertFalse(social, social.contains("what is on your plate"))
        assertFalse(social, social.contains("No greetings"))
        val work = cue(WakeReason.STANDUP, social = false)
        assertTrue("a work room keeps its standup", work.contains("what is on your plate"))
    }

    @Test
    fun `the greeting reaches the cue only in a chat room`() {
        val base = RoomTurnInputs(
            conversationId = Uuid.random(),
            speaker = leonie,
            wake = RoomWake(leonie, isLast = false, reason = WakeReason.WAVE, greeting = true),
            hostId = marianne,
            members = listOf(marianne, leonie),
            names = names,
            ownerName = "Sam",
        )
        assertFalse(buildRoomPromptContext(base.copy(social = true))!!.cue!!.contains(ROOM_PASS_TOOL))
        val work = buildRoomPromptContext(base)!!.cue!!
        assertTrue("a work room's members say hello back only if they have something to add", work.contains(RoomPreamble.QUIET))
    }

    // ---- member to member ----

    @Test
    fun `a chat room allows two free member-to-member turns`() {
        val guard = ContinueGuards().guardFor(Uuid.random(), continuing = false, budget = RoomConfig.SOCIAL_HOPS)
        assertEquals(2, guard.budget)
        guard.spend(leonie, marianne, "Marianne, you're unbelievable")
        assertFalse(guard.exhausted)
        guard.spend(marianne, leonie, "Leonie, stop it")
        assertTrue(guard.exhausted)
        assertEquals(RoomConfig.MAX_HOPS, ContinueGuards().guardFor(Uuid.random(), continuing = false).budget)
    }

    @Test
    fun `in a chat room a short agreement stays a message`() {
        val chime = RoomCommit.judged(RoomWake(leonie, isLast = false, reason = WakeReason.CHIME, addressedBy = marianne))
        val said = "Yes, exactly!"
        assertEquals(CommitDecision.Post, RoomCommit.decide(said, false, chime, "Leonie", names, emptyList(), keepsAgreement = true))
        assertTrue(RoomCommit.decide(said, false, chime, "Leonie", names, emptyList()) is CommitDecision.React)
        assertTrue("an explicit reaction is still one", RoomCommit.decide("REACT 😂", false, chime, "Leonie", names, emptyList(), keepsAgreement = true) is CommitDecision.React)
    }

    // ---- a swipe-reply never quotes a whisper (review Minor 8) ----

    @Test
    fun `a swipe-reply to a whispered answer quotes nothing of it`() {
        val whispered = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("Only for you: the surprise is on Friday.")),
            speakerId = leonie,
            annotations = listOf(me.rerere.ai.ui.UIMessageAnnotation.RoomTurn(reason = RoomProjection.WHISPER_REASON)),
        )
        val open = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("Night all.")), speakerId = leonie)
        val swipe = UIMessage.user("what?").copy(annotations = listOfNotNull(RoomProjection.ownerTag(leonie, false, false, whispered.id)))
        val quoted = RoomProjection.repliedText(swipe, listOf(whispered, open, swipe), leonie)
        assertEquals("Night all.", quoted)
    }

    // ---- which kind ----

    @Test
    fun `the kind is his pick, and an old room without one keeps the kind its purpose gave it`() {
        listOf("Sparring pair", "Investment council", "Brainstorm", "coding help", "планируем поездку").forEach {
            assertEquals(it, RoomKind.WORK, RoomConfig(purpose = it).kindOf())
            assertEquals(it, RoomKind.SOCIAL, RoomConfig(purpose = it, kind = RoomKind.SOCIAL).kindOf())
        }
        listOf("Late chat", "Board games night", "planet talk", "").forEach {
            assertEquals(it, RoomKind.SOCIAL, RoomConfig(purpose = it).kindOf())
            assertEquals(it, RoomKind.WORK, RoomConfig(purpose = it, kind = RoomKind.WORK).kindOf())
        }
        val done = TeamTaskState(id = "t1", goal = "plan the trip", lead = marianne.toString(), phase = TeamPhase.DONE)
        assertEquals("an old room that ran a team task was read as work, and stays work", RoomKind.WORK, RoomConfig(purpose = "", teamTask = done).kindOf())
        assertEquals("his pick wins", RoomKind.SOCIAL, RoomConfig(purpose = "", teamTask = done, kind = RoomKind.SOCIAL).kindOf())
        assertEquals(RoomKind.WORK, RoomConfig(purpose = "", teamTask = done, kind = RoomKind.WORK).kindOf())
    }

    @Test
    fun `open board items no longer make a room a work room, and the budget agrees`() {
        val room = RoomConfig(purpose = "Late chat")
        assertEquals(RoomKind.SOCIAL, room.kindOf())
        assertFalse(room.carriesWork())
        assertEquals(RoomConfig.DEFAULT_DAILY_CAP_USD * RoomConfig.SOCIAL_CAP_FACTOR, room.capUsd!!, 0.0001)
    }
}
