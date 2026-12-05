package me.rerere.rikkahub.room

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import kotlin.uuid.Uuid

/** N4: a chat room's members take their own turns, stream side by side, and talk to each other. */
class RoomNaturalTurnsTest {

    private val marianne = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001")
    private val leonie = Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002")
    private val vera = Uuid.parse("cccccccc-0000-0000-0000-000000000003")
    private val names = mapOf(marianne to "Marianne", leonie to "Leonie", vera to "Vera")

    // ---- greetings and goodbyes ----

    @Test
    fun `a message that opens with a hello or goodbye is a greeting, in English, Russian and Azerbaijani`() {
        listOf(
            "hey", "hii", "hi all", "hiya", "yo", "hello?", "hey how are you?", "good morning", "good evening all",
            "good night", "good night all", "good afternoon", "gm", "gn", "bye!", "byeee", "goodbye", "see you", "see ya",
            "👋", "привет", "пока", "доброе утро", "hələlik", "salam",
            // "night", "morning" and "later" alone, or with a word for the group, three words at most.
            "morning!", "night!", "night all", "morning guys", "later!",
            // A word or two of lead-in before the goodbye.
            "ok good night", "thanks, good night!", "alright bye", "thank you, good night all",
        ).forEach { assertTrue(it, RoomAck.isGreeting(it)) }
    }

    @Test
    fun `an ordinary late-night message is not a greeting`() {
        listOf(
            "last night was rough", "this morning I went for a run", "later tonight?", "night shift again", "tomorrow morning?",
            "morning was awful", "hey, can you book me a table for eight tonight?", "where should we eat?", "thanks",
            "I said hi to her yesterday", "haha", "",
        ).forEach { assertFalse(it, RoomAck.isGreeting(it)) }
    }

    @Test
    fun `a lead-in never turns a question about later, night or morning into a hello or goodbye`() {
        listOf(
            "and later?", "so later tonight?", "oh morning already?", "well night shift again", "so evening plans?",
            "later?", "well later?",
        ).forEach { assertFalse(it, RoomAck.isGreeting(it)) }
        listOf(
            "ok later", "oh morning!", "k bye", "all right bye",
            "ok good night", "thanks, good night!", "alright bye", "thank you, good night all",
        ).forEach { assertTrue(it, RoomAck.isGreeting(it)) }
    }

    @Test
    fun `hellos and goodbyes in his languages, group word first and local lead-ins too`() {
        listOf(
            "Всем привет", "Всем спокойной ночи", "Hamıya salam", "Herkese iyi geceler",
            "Ладно, спокойной ночи", "Ладно, всем пока", "Спасибо, пока", "Sağ ol, hələlik", "Tamam, iyi geceler",
            "Ну всё, пока", "Ну все пока", "Hadi iyi geceler", "доброй ночи", "добрый день", "до встречи", "увидимся",
            "salamlar", "axşamın xeyir", "günortan xeyir", "hoşça kal", "hoşçakal", "iyi günler",
        ).forEach { assertTrue(it, RoomAck.isGreeting(it)) }
        listOf(
            "всем нужен отпуск", "спасибо за помощь", "ну что там с бюджетом?", "hamıya çatmadı",
            "tamam, yarın konuşuruz mu?", "увидимся завтра в офисе в десять утра",
        ).forEach { assertFalse(it, RoomAck.isGreeting(it)) }
        assertFalse(RoomAck.isAckOnly("Спасибо, пока"))
        assertFalse(RoomAck.isAckOnly("Sağ ol, hələlik"))
    }

    @Test
    fun `poka and helelik also mean for now, so they are a goodbye only with nothing else to say`() {
        listOf(
            "Хорошо, пока подумаю", "Ладно, пока не надо", "Ну пока не знаю", "Все пока спят", "Yaxşı, hələlik gözləyək",
            "Tamam, hələlik belə qalsın", "пока не знаю", "пока?",
        ).forEach { assertFalse(it, RoomAck.isGreeting(it)) }
        listOf(
            "пока", "пока всем", "Ладно, всем пока", "Спасибо, пока", "Sağ ol, hələlik", "hələlik hamıya", "пока-пока",
            "пока, до завтра", "helelik",
        ).forEach { assertTrue(it, RoomAck.isGreeting(it)) }
    }

    @Test
    fun `after poka or helelik a goodnight, a thank-you or a word for the group still makes a goodbye`() {
        listOf(
            "Всё, пока, спокойной ночи", "Hələlik, gecəniz xeyrə", "Пока, спасибо!", "Hələlik, sağ olun", "Пока, ребята",
            "пока народ", "hələlik uşaqlar", "hələlik dostlar", "helelik hamiya", "hələlik hamınıza", "Ребята, пока",
        ).forEach { assertTrue(it, RoomAck.isGreeting(it)) }
        listOf(
            "Хорошо, пока подумаю", "Ладно, пока не надо", "Ну пока не знаю", "Все пока спят", "Yaxşı, hələlik gözləyək",
            "Tamam, hələlik belə qalsın", "пока не знаю", "пока хорошо", "Ребята, кто знает?", "uşaqlar gəlir",
        ).forEach { assertFalse(it, RoomAck.isGreeting(it)) }
    }

    @Test
    fun `a word for the group may come before or between the lead-ins`() {
        listOf("Всем спасибо, пока", "Thanks all, good night", "Thank you all, bye", "all right bye")
            .forEach { assertTrue(it, RoomAck.isGreeting(it)) }
        listOf("всем нужен отпуск", "all night", "all morning", "thanks all for the help")
            .forEach { assertFalse(it, RoomAck.isGreeting(it)) }
    }

    @Test
    fun `all before night or morning is how long, even after a lead-in`() {
        listOf("Well, all night.", "Oh, all morning.", "ok all night", "so all evening").forEach { assertFalse(it, RoomAck.isGreeting(it)) }
        listOf("Thanks all, good night", "ok all, bye").forEach { assertTrue(it, RoomAck.isGreeting(it)) }
    }

    @Test
    fun `arkadaslar is the Turkish word for the group`() {
        listOf("Arkadaşlar, iyi geceler", "iyi geceler arkadaşlar", "Arkadaslar selam", "Tamam arkadaşlar, iyi geceler")
            .forEach { assertTrue(it, RoomAck.isGreeting(it)) }
        assertFalse(RoomAck.isGreeting("arkadaşlar yarın geliyor"))
    }

    @Test
    fun `all with a comma or a bang after it is the group, even before night or morning`() {
        listOf("Thanks all, night!", "ok all, later", "thanks all, morning", "Thanks all! night", "All, good night")
            .forEach { assertTrue(it, RoomAck.isGreeting(it)) }
        listOf("Well, all night.", "Oh, all morning.", "ok all night", "all night").forEach { assertFalse(it, RoomAck.isGreeting(it)) }
    }

    @Test
    fun `more ways to say thanks or so before a goodbye, never and`() {
        listOf(
            "Sağ olun, hələlik", "Çox sağol, hələlik", "Спасибо большое, пока", "teşekkür ederim, iyi geceler", "tşk, bye",
            "So, good night everyone", "ok so bye",
        ).forEach { assertTrue(it, RoomAck.isGreeting(it)) }
        listOf("so later tonight?", "so evening plans?", "and later?", "and bye").forEach { assertFalse(it, RoomAck.isGreeting(it)) }
    }

    // ---- who answers ----

    private fun input(text: String, social: Boolean = true, followUp: Uuid? = null, members: List<Uuid> = listOf(marianne, leonie)) =
        WaveInput(
            text = text, members = members, hostId = marianne, names = names, ownerName = "Sam",
            leadFirst = true, social = social, followUp = followUp,
        )

    @Test
    fun `in a chat room a hello wakes everyone at once, and none of them is offered PASS`() {
        // People say hi back at the same time: nobody waits for the host's whole reply.
        val plan = RoomWavePlanner.plan(input("hey")) as WavePlan.Wake
        assertEquals(listOf(marianne, leonie), plan.wakes.map { it.member })
        assertTrue(plan.wakes.all { it.reason == WakeReason.WAVE && it.greeting })
        assertTrue(plan.chimes.isEmpty())
        val work = RoomWavePlanner.plan(input("hey", social = false)) as WavePlan.Wake
        assertEquals("a work room is unchanged", WakeReason.HOST, work.wakes.single().reason)
        assertFalse((work.wakes + work.chimes).any { it.greeting })
        val plain = RoomWavePlanner.plan(input("I finally finished the book.")) as WavePlan.Wake
        assertEquals(WakeReason.HOST, plain.wakes.single().reason)
        assertFalse((plain.wakes + plain.chimes).any { it.greeting })
    }

    @Test
    fun `a chat room's hello is never narrowed by the pick`() {
        val trio = listOf(marianne, leonie, vera)
        val hello = RoomWavePlanner.plan(input("hey", members = trio).copy(leadFirst = false)) as WavePlan.Wake
        assertTrue(RoomWavePlanner.pickCandidates(hello).isEmpty())
        val plain = RoomWavePlanner.plan(input("I finally finished the book.", members = trio).copy(leadFirst = false)) as WavePlan.Wake
        assertEquals(trio, RoomWavePlanner.pickCandidates(plain))
    }

    @Test
    fun `a goodnight to the room is for everyone, not a follow-up to the last member he talked to`() {
        val night = RoomWavePlanner.plan(input("good night", followUp = leonie)) as WavePlan.Wake
        assertEquals(listOf(marianne, leonie), night.wakes.map { it.member })
        assertTrue(night.wakes.all { it.reason == WakeReason.WAVE })
        val more = RoomWavePlanner.plan(input("which one?", followUp = leonie)) as WavePlan.Wake
        assertEquals("an ordinary follow-up still goes to her", WakeReason.REPLY, more.wakes.single().reason)
        assertEquals(leonie, more.wakes.single().member)
    }

    @Test
    fun `a hello to everyone by name is a greeting to all of them too`() {
        val plan = RoomWavePlanner.plan(input("hi guys")) as WavePlan.Wake
        assertTrue(plan.wakes.all { it.reason == WakeReason.EVERYONE && it.greeting })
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
    fun `a member's own turn says to speak naturally, or PASS as a real person would stay quiet`() {
        val text = cue(WakeReason.CHIME)
        assertTrue(text, text.contains("Your turn in the chat. Say what you'd naturally say here, in your own voice and length."))
        assertTrue(text, text.contains("If a real person in your place would stay quiet, answer only PASS."))
        assertTrue(text, text.endsWith("Stay in character as Leonie."))
    }

    @Test
    fun `on a hello nobody is offered PASS, chatty and quiet ones included`() {
        listOf(
            cue(WakeReason.WAVE, greeting = true),
            cue(WakeReason.WAVE, greeting = true, voice = RoomVoice.CHATTY),
            cue(WakeReason.WAVE, greeting = true, voice = RoomVoice.QUIET),
            cue(WakeReason.EVERYONE, greeting = true),
        ).forEach { text ->
            assertFalse(text, text.contains("PASS"))
            assertFalse(text, text.contains("quiet one"))
            assertTrue(text, text.contains("say something back"))
        }
        assertTrue("a plain host turn may still leave it to the one he meant", cue(WakeReason.HOST, othersDue = true).contains("PASS"))
    }

    @Test
    fun `chatty joins in freely, quiet speaks only with something real to say`() {
        val chatty = cue(WakeReason.CHIME, voice = RoomVoice.CHATTY)
        assertTrue(chatty, chatty.contains("jump in freely"))
        val quiet = cue(WakeReason.CHIME, voice = RoomVoice.QUIET)
        assertTrue(quiet, quiet.contains("speak only when you have something real to say"))
    }

    @Test
    fun `a chat room's comeback no longer ends the exchange, a work room's still does`() {
        val social = cue(WakeReason.COMEBACK, note = "Too loud.")
        assertFalse(social, social.contains("ends the exchange"))
        assertFalse(social, social.contains("anyone else"))
        val work = cue(WakeReason.COMEBACK, social = false, note = "Too loud.")
        assertTrue(work, work.contains("this ends the exchange"))
    }

    @Test
    fun `a worker's result is handed back in the member's own words, never as board work`() {
        val social = cue(WakeReason.CONTINUED, note = RoomPreamble.WORKER_RESULT_NOTE)
        assertTrue(social, social.contains("The helper you sent off came back"))
        assertTrue(social, social.contains("(from the app, not from Sam)"))
        assertFalse(social, social.contains("board"))
        assertFalse(social, social.contains("PASS"))
        val work = cue(WakeReason.CONTINUED, social = false, note = RoomPreamble.WORKER_RESULT_NOTE)
        assertTrue(work, work.contains("A sub-agent you dispatched finished"))
        assertTrue(work, work.contains("Do not PASS."))
        assertFalse(work, work.contains("board"))
        val boardWork = cue(WakeReason.CONTINUED, social = false)
        assertTrue("without the note the work wording stays", boardWork.contains("Work you own on the board is still open"))
    }

    @Test
    fun `a chat room's other app reports come back in plain words, with no board and no PASS`() {
        val social = cue(WakeReason.CONTINUED)
        assertTrue(social, social.contains("Something you started came back (from the app, not from Sam)"))
        assertFalse(social, social.contains("board"))
        assertFalse(social, social.contains("PASS"))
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
            mode = RoomMode.MENTION,
            names = names,
            ownerName = "Sam",
            wave = true,
        )
        assertFalse(buildRoomPromptContext(base.copy(social = true))!!.cue!!.contains("PASS"))
        assertTrue(buildRoomPromptContext(base)!!.cue!!.contains("PASS"))
    }

    // ---- the stagger ----

    @Test
    fun `no member starts showing within 600 ms of the one before it`() {
        var now = 1_000L
        val stagger = RoomStagger(clock = { now })
        assertTrue(stagger.tryStart(marianne))
        now += 200
        assertFalse(stagger.tryStart(leonie))
        assertEquals(400L, stagger.waitMs(leonie))
        assertTrue("one that started keeps showing", stagger.tryStart(marianne))
        now += 400
        assertTrue(stagger.tryStart(leonie))
        assertFalse(stagger.tryStart(vera))
        now += 600
        assertTrue(stagger.tryStart(vera))
        assertEquals(listOf(marianne, leonie, vera), stagger.order())
        assertEquals(0L, stagger.waitMs(leonie))
    }

    @Test
    fun `a reply shown whole at its end waits for its place`() = runBlocking {
        val stagger = RoomStagger(gapMs = 150)
        assertTrue(stagger.tryStart(marianne))
        val started = System.currentTimeMillis()
        withTimeout(2_000) { stagger.awaitStart(leonie) }
        assertTrue(System.currentTimeMillis() - started >= 100)
        assertTrue(stagger.hasStarted(leonie))
    }

    @Test
    fun `words the stagger held back show on the next ask, with no new chunk`() {
        var mayShow = false
        val writes = Collections.synchronizedList(mutableListOf<List<UIMessage>>())
        var state = Conversation.ofId(Uuid.random())
        val turn = RoomMemberTurn(
            member = leonie,
            wake = RoomWake(leonie, isLast = false, reason = WakeReason.CHIME),
            kind = RoomMemberTurn.Kind.HOP,
            anchorId = null,
            write = { transform ->
                state = transform(state)
                writes += state.currentMessages
            },
            mayShow = { mayShow },
        )
        turn.apply(listOf(UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("Hey you, night owl! Still up?")))))
        assertTrue("held: the stagger said not yet", writes.isEmpty())
        mayShow = true
        turn.flush()
        assertEquals("Hey you, night owl! Still up?", state.currentMessages.single().toText())
        assertTrue(turn.wordsShown())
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
    fun `a chat room's comeback may ask someone, a work room's hands nothing on`() {
        val comeback = MemberTurnResult(
            marianne,
            RoomWake(marianne, isLast = false, reason = WakeReason.COMEBACK, addressedBy = leonie),
            TurnOutcome.Spoke,
            Uuid.random(),
            "Vera, back me up here?",
        )
        val asked = HopDetection.Hop(vera, "Vera, back me up here?")
        assertEquals(asked, RoomLeadFirst.handsOn(comeback, asked, marianne, setOf(leonie), social = true))
        assertEquals(HopDetection.None, RoomLeadFirst.handsOn(comeback, asked, marianne, setOf(leonie)))
    }

    @Test
    fun `in a chat room a short agreement stays a message`() {
        val chime = RoomCommit.judged(RoomWake(leonie, isLast = false, reason = WakeReason.CHIME, addressedBy = marianne))
        val said = "Yes, exactly!"
        assertEquals(CommitDecision.Post, RoomCommit.decide(said, false, chime, "Leonie", names, emptyList(), keepsAgreement = true))
        assertTrue(RoomCommit.decide(said, false, chime, "Leonie", names, emptyList()) is CommitDecision.React)
        assertTrue(RoomCommit.speaks(said, false, chime, "Leonie", names, keepsAgreement = true))
        assertTrue("an explicit reaction is still one", RoomCommit.decide("REACT 😂", false, chime, "Leonie", names, emptyList(), keepsAgreement = true) is CommitDecision.React)
    }

    // ---- the stagger poller's race (I1) ----

    @Test
    fun `asking again never rolls a reply back to an older chunk`() {
        // The stream writes newer and newer text while the stagger keeps asking again: the reply
        // always ends on the stream's last chunk.
        val turn = RoomMemberTurn(
            member = leonie,
            wake = RoomWake(leonie, isLast = false, reason = WakeReason.CHIME),
            kind = RoomMemberTurn.Kind.HOP,
            anchorId = null,
            write = { },
            mayShow = { false },
        )
        val id = Uuid.random()
        val done = java.util.concurrent.atomic.AtomicBoolean(false)
        val asker = Thread { while (!done.get()) turn.flush() }.apply { start() }
        repeat(3_000) { n ->
            turn.apply(listOf(UIMessage(id = id, role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("x".repeat(n + 1))))))
        }
        done.set(true)
        asker.join()
        assertEquals(3_000, turn.finalText().length)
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
    fun `old template rooms and rooms that ran a team task read as work`() {
        listOf("Sparring pair", "Investment council", "Brainstorm", "brainstorming session", "coding help", "планируем поездку").forEach {
            assertEquals(it, RoomKind.WORK, RoomConfig(purpose = it).kindOf())
        }
        listOf("board games night", "Board game club", "планета", "новый планшет", "Late chat", "").forEach {
            assertEquals(it, RoomKind.SOCIAL, RoomConfig(purpose = it).kindOf())
        }
        val done = TeamTaskState(id = "t1", goal = "plan the trip", lead = marianne.toString(), phase = TeamPhase.DONE)
        assertEquals("a blank room that ran a team task", RoomKind.WORK, RoomConfig(purpose = "", teamTask = done).kindOf())
        assertEquals("his pick still wins", RoomKind.SOCIAL, RoomConfig(purpose = "", teamTask = done, kind = RoomKind.SOCIAL).kindOf())
    }

    @Test
    fun `open board items no longer make a room a work room, and the budget agrees`() {
        val room = RoomConfig(purpose = "Late chat")
        assertEquals(RoomKind.SOCIAL, room.kindOf())
        assertFalse(room.carriesWork())
        assertEquals(RoomConfig.DEFAULT_DAILY_CAP_USD * RoomConfig.SOCIAL_CAP_FACTOR, room.capUsd!!, 0.0001)
    }
}
