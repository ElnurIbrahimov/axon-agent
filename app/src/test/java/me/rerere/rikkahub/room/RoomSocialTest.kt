package me.rerere.rikkahub.room

import me.rerere.rikkahub.data.ai.StyleSignals
import me.rerere.rikkahub.data.ai.deriveStyleDirective
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/** N3: chat rooms talk like a group chat of characters; work rooms keep their machinery. */
class RoomSocialTest {

    private val marianne = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001")
    private val leonie = Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002")
    private val roster = listOf(
        RoomMemberCard(marianne, "Marianne", role = "plans and decides", isLead = true),
        RoomMemberCard(leonie, "Leonie", role = "travel and bookings"),
    )

    // ---- which kind a room is ----

    @Test
    fun `a room with no purpose, or one that reads like a hangout, is a chat room`() {
        listOf("", "  ", "Late chat", "Night owls", "planet talk", "Болтовня", "Gecə söhbəti").forEach { purpose ->
            assertEquals(purpose, RoomKind.SOCIAL, RoomConfig(purpose = purpose).kindOf())
        }
    }

    @Test
    fun `a purpose that reads like a task or a goal makes a work room, in English, Russian and Azerbaijani`() {
        listOf(
            "plan the Lisbon trip", "Board of advisors", "Research crew", "budget review", "Launch strategy",
            "decide on the car", "Side project", "Планируем отпуск", "Бюджет семьи", "Layihə müzakirəsi", "Büdcə",
        ).forEach { purpose ->
            assertEquals(purpose, RoomKind.WORK, RoomConfig(purpose = purpose).kindOf())
        }
    }

    @Test
    fun `a running team task makes a work room, and his own pick wins over everything`() {
        // N4: open board items no longer count (RoomNaturalTurnsTest).
        val running = RoomConfig(teamTask = TeamTaskState(id = "t1", goal = "compare hotels", lead = marianne.toString()))
        assertEquals(RoomKind.WORK, running.kindOf())
        assertEquals(RoomKind.SOCIAL, RoomConfig(purpose = "plan the trip", kind = RoomKind.SOCIAL).kindOf())
        assertEquals(RoomKind.WORK, RoomConfig(kind = RoomKind.WORK).kindOf())
    }

    @Test
    fun `an old room reads with no stored kind, and his pick is stored`() {
        val old = RoomConfig.decode("""{"purpose":"Late chat","dailyCapUsd":1.0}""")
        assertNull(old.kind)
        assertEquals(RoomKind.SOCIAL, old.kindOf())
        val picked = RoomConfig.decode(RoomConfig.encode(old.copy(kind = RoomKind.WORK)))
        assertEquals(RoomKind.WORK, picked.kind)
        assertFalse("nothing is stored until he picks", RoomConfig.encode(RoomConfig(purpose = "Late chat")).contains("kind"))
    }

    @Test
    fun `the work tools ride a work room or a running team task, never a chat room`() {
        assertFalse(RoomConfig().carriesWork())
        assertTrue(RoomConfig(purpose = "plan the trip").carriesWork())
        val running = RoomConfig(kind = RoomKind.SOCIAL, teamTask = TeamTaskState(id = "t1", goal = "compare hotels", lead = marianne.toString()))
        assertTrue(running.carriesWork())
    }

    // ---- budget ----

    @Test
    fun `a chat room's default daily limit is double, and a limit he set still wins`() {
        assertEquals(1.0, RoomConfig().capUsd!!, 0.0001)
        assertEquals(0.5, RoomConfig(purpose = "plan the trip").capUsd!!, 0.0001)
        assertEquals("a limit set before this build", 2.0, RoomConfig(dailyCapUsd = 2.0).capUsd!!, 0.0001)
        assertEquals(0.5, RoomConfig().withCap(0.5).capUsd!!, 0.0001)
        assertNull(RoomConfig().withCap(0.0).capUsd)
        assertTrue(RoomConfig().overBudget("2026-11-28").not())
        val spent = RoomConfig(spend = RoomSpend(day = "2026-11-28", usd = 0.7))
        assertFalse("a chat room is not stopped at the work limit", spent.overBudget("2026-11-28"))
        assertTrue(spent.copy(purpose = "plan the trip").overBudget("2026-11-28"))
    }

    // ---- his name ----

    @Test
    fun `his nickname wins, else the name his user profile uses`() {
        assertEquals("Dana", RoomOwnerName.resolve("Dana", listOf("Sam is a cook.")))
        assertEquals("Dana", RoomOwnerName.resolve("", listOf(null, "Dana is a Lisbon-based product designer.")))
        listOf(
            "Name: Dana. Lives in Lisbon.",
            "The user, Dana, lives in Lisbon and designs apps.",
            "The user's name is Dana Hale; he lives in Lisbon.",
            "Dana Hale, a product designer from Lisbon.",
            "Dana (Lisbon, designer) prefers short answers.",
        ).forEach { profile -> assertEquals(profile, "Dana", RoomOwnerName.fromProfile(profile)) }
        listOf(
            "Lives in Lisbon; works in product design.",
            "He prefers short answers.",
            "The user is Portuguese and works in design.",
            "Lisbon-based designer who likes short answers.",
            "",
        ).forEach { profile -> assertNull(profile, RoomOwnerName.fromProfile(profile)) }
        assertEquals("", RoomOwnerName.resolve("", listOf("He prefers short answers.")))
    }

    @Test
    fun `with no name known the rooms never call him Owner, and tell members to call him you`() {
        val label = RoomOwnerName.label("")
        assertFalse(label.equals("owner", ignoreCase = true))
        assertEquals("Dana", RoomOwnerName.label(" Dana "))
        val inputs = RoomTurnInputs(
            conversationId = Uuid.random(),
            speaker = leonie,
            wake = RoomWake(leonie, isLast = false, reason = WakeReason.CHIME),
            hostId = marianne,
            members = listOf(marianne, leonie),
            mode = RoomMode.MENTION,
            names = mapOf(marianne to "Marianne", leonie to "Leonie"),
            ownerName = "",
            wave = true,
        )
        listOf(inputs, inputs.copy(social = true)).forEach { turn ->
            val context = buildRoomPromptContext(turn)!!
            val all = context.preamble + "\n" + context.cue
            assertFalse(all, Regex("(?i)\\bowner\\b").containsMatchIn(all))
            assertTrue(all, all.contains("call him \"you\""))
            assertEquals(label, context.projection!!.ownerName)
        }
        val picks = RoomSelector.readPrompt("", "hey", "Marianne", "Hey you!", emptyList(), listOf(RoomSelector.Candidate("Leonie", "", RoomVoice.NORMAL, 0)))
        assertFalse(picks, Regex("(?i)\\bowner\\b").containsMatchIn(picks))
        val pick = RoomSelector.prompt("", "hey all", emptyList(), listOf(RoomSelector.Candidate("Leonie", "", RoomVoice.NORMAL, 0)))
        assertFalse(pick, Regex("(?i)\\bowner\\b").containsMatchIn(pick))
        listOf(RoomSumUp.note(""), RoomStanding.prompt("", "q", listOf("A" to "x", "B" to "y"), null), RoomDaily.minutesPrompt("", "t", emptyList()))
            .forEach { text -> assertFalse(text, Regex("(?i)\\bowner\\b").containsMatchIn(text)) }
    }

    // ---- the chat room's rules ----

    private fun socialRules(self: Uuid = leonie, owner: String = "Dana", purpose: String = "", liveTask: Boolean = false, liveBoard: Boolean = false) =
        RoomPreamble.build(
            self = self, roster = roster, ownerName = owner, mode = RoomMode.MENTION, wave = true,
            purpose = purpose, liveTask = liveTask, liveBoard = liveBoard, social = true,
        )

    @Test
    fun `a chat room's rules are a group chat of characters, with the character first`() {
        val text = socialRules()
        assertTrue(text, text.contains("You're Leonie, in a group chat with Dana and Marianne."))
        assertTrue(text, text.contains("Your character comes first"))
        assertTrue(text, text.contains("Greetings, thanks and small talk are fine"))
        assertTrue(text, text.contains("Agreeing can be a message"))
        assertTrue(text, text.contains("Never write lines for anyone else or speak for them"))
        listOf("AI agent", "colleague", "TEAM TASK", "no greetings", "Agreeing is a reaction", "Termux", "the only human", "sentences")
            .forEach { banned -> assertFalse("$banned in: $text", text.contains(banned, ignoreCase = true)) }
        assertFalse(text, Regex("\\blead\\b").containsMatchIn(text))
        assertFalse("no roles, no job titles", text.contains("travel and bookings"))
    }

    @Test
    fun `a chat room's purpose is its mood, not a topic to keep to`() {
        val text = socialRules(purpose = "Late chat")
        assertTrue(text, text.contains("This chat: Late chat."))
        assertFalse(text, text.contains("Keep to it"))
    }

    @Test
    fun `a chat room carries the board rules only while a team task runs`() {
        assertFalse(socialRules(liveBoard = true).contains("room_board"))
        assertTrue(socialRules(liveTask = true).contains("room_board"))
    }

    // ---- the chat room's cues ----

    private fun socialCue(
        reason: WakeReason,
        note: String? = null,
        request: String? = null,
        voice: RoomVoice = RoomVoice.NORMAL,
        othersDue: Boolean = false,
        passedAlone: Boolean = false,
        voiceCard: String = "",
    ) = RoomPreamble.cue(
        RoomCue(
            reason = reason, ownerName = "Dana", leadName = "Marianne", addressedByName = "Marianne", note = note,
            request = request, voice = voice, othersDue = othersDue, passedAlone = passedAlone,
            selfName = "Leonie", role = "travel and bookings", voiceCard = voiceCard, social = true, hopsLeft = 1,
        )
    )

    @Test
    fun `every chat cue ends in character, with no sentence counts and no meeting words`() {
        val sentenceCount = Regex("""\d+\s*-\s*\d+ sentences|\b\d+ sentences|one or two sentences""")
        val cues = listOf(
            socialCue(WakeReason.HOST, othersDue = true), socialCue(WakeReason.HOST), socialCue(WakeReason.HOST, passedAlone = true),
            socialCue(WakeReason.MENTIONED), socialCue(WakeReason.CHIME), socialCue(WakeReason.CHIME, note = "say hi back"),
            socialCue(WakeReason.WAVE), socialCue(WakeReason.OPEN_FLOOR), socialCue(WakeReason.ADDRESSED, request = "Leonie, back me up?"),
            socialCue(WakeReason.ADDRESSED), socialCue(WakeReason.COMEBACK, note = "Too loud."), socialCue(WakeReason.EVERYONE),
            socialCue(WakeReason.REPLY, note = "Which one?"), socialCue(WakeReason.WHISPER), socialCue(WakeReason.RAISED_HAND, note = "x"),
        )
        cues.forEach { text ->
            assertTrue(text, text.endsWith("Stay in character as Leonie."))
            assertFalse(text, sentenceCount.containsMatchIn(text))
            assertFalse(text, text.contains("colleague", ignoreCase = true))
            assertFalse(text, text.contains("from your role"))
            assertFalse(text, text.contains("no padding"))
            assertFalse(text, text.contains("PASS:"))
        }
    }

    @Test
    fun `a chat cue keeps the voice card just before the last line`() {
        val text = socialCue(WakeReason.MENTIONED, voiceCard = "dry wit, teases Marianne")
        assertTrue(text, text.endsWith("How you talk here: dry wit, teases Marianne.\n\nStay in character as Leonie."))
    }

    @Test
    fun `the chat host leaves the others their part, and a lone host must reply`() {
        val shared = socialCue(WakeReason.HOST, othersDue = true)
        assertTrue(shared, shared.contains("leave their part to them"))
        assertTrue(shared, shared.contains("reply with just PASS"))
        val alone = socialCue(WakeReason.HOST)
        assertTrue(alone, alone.contains("Nobody else is answering this message, so reply yourself"))
        assertTrue(alone, alone.contains("don't PASS"))
        val again = socialCue(WakeReason.HOST, passedAlone = true)
        assertTrue(again, again.contains("nobody else will answer"))
        listOf(shared, alone, again).forEach { assertTrue(it, it.contains("speak for", ignoreCase = true)) }
    }

    @Test
    fun `a chat chime-in may just say hi back, and chatty means joining in`() {
        val plain = socialCue(WakeReason.CHIME)
        assertTrue(plain, plain.contains("Say what you'd naturally say here, in your own voice and length."))
        assertFalse(plain, plain.contains("REACT 👍"))
        assertTrue(socialCue(WakeReason.CHIME, voice = RoomVoice.CHATTY).contains("You like to join in"))
        assertTrue(socialCue(WakeReason.CHIME, voice = RoomVoice.QUIET).contains("quiet one"))
        val hinted = socialCue(WakeReason.CHIME, note = "say hi back")
        assertTrue(hinted, hinted.contains("something like: \"say hi back\""))
        assertTrue(hinted, hinted.contains("that, or something better"))
    }

    @Test
    fun `a work room keeps its rules and cues`() {
        val work = RoomPreamble.build(self = leonie, roster = roster, ownerName = "Dana", mode = RoomMode.MENTION, wave = true)
        assertTrue(work.contains("one of the AI agents"))
        assertTrue(work.contains("TEAM TASK"))
        val cue = RoomPreamble.cue(RoomCue(WakeReason.MENTIONED, ownerName = "Dana", leadName = "Marianne", selfName = "Leonie", role = "travel"))
        assertTrue(cue, cue.contains("Answer as Leonie, from your role: travel."))
    }

    // ---- what a chat room shows ----

    @Test
    fun `a chat room's composer offers Everyone and Whisper, a work room all four`() {
        assertEquals(listOf(RoomComposerChip.EVERYONE, RoomComposerChip.WHISPER), RoomComposer.chips(parallel = true, social = true))
        assertEquals(RoomComposerChip.entries, RoomComposer.chips(parallel = true, social = false))
        assertEquals(listOf(RoomComposerChip.EVERYONE), RoomComposer.chips(parallel = false, social = true))
    }

    @Test
    fun `in a room the style hint keeps his tone and language but no length`() {
        val short = StyleSignals(sampleCount = 8, averageLength = 12, emojiRate = 0.5, casualRate = 0.9, cyrillicRate = 0.0, azeriRate = 0.3)
        assertTrue(deriveStyleDirective(short)!!.contains("tight and scannable"))
        val room = deriveStyleDirective(short, room = true)!!
        assertFalse(room, room.contains("tight and scannable"))
        assertTrue(room, room.contains("casual"))
        assertTrue(room, room.contains("language of the moment"))
    }
}
