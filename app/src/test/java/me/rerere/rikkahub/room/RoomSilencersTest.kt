package me.rerere.rikkahub.room

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.Reaction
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
 * N2, the silencers: the engine rules that kept members quiet, folded them into "agrees", lost
 * their replies, or left a message nobody answered.
 */
class RoomSilencersTest {

    private val marianne = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001")
    private val leonie = Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002")
    private val vera = Uuid.parse("cccccccc-0000-0000-0000-000000000003")
    private val names = mapOf(marianne to "Marianne", leonie to "Leonie Whitfield", vera to "Vera")
    private val roster = listOf(marianne, leonie, vera)

    private fun input(text: String) =
        WaveInput(text = text, members = roster, hostId = marianne, names = names, ownerName = "Sam", leadFirst = true)

    private fun said(member: Uuid, text: String, at: Int = 0) = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = if (text.isEmpty()) emptyList() else listOf(UIMessagePart.Text(text)),
        speakerId = member,
        createdAt = t(at),
    )

    private fun t(seconds: Int) = LocalDateTime(2026, 11, 28, 22, 0, seconds)

    // ---- A3: a greeting is never an acknowledgement ----

    @Test
    fun `hi, hii and hiii are greetings, never laughter or an ack`() {
        listOf(
            "hi", "hii", "hiii", "Hi!", "hi Marianne", "hi @Marianne", "hey", "heyyy", "hello", "👋", "salam", "привет",
            "selam", "good night", "good morning 👋", "morning", "yo",
        ).forEach { assertFalse(it, RoomAck.isAckOnly(it, rosterNames = names.values, ownerName = "Sam")) }
        listOf("haha", "hehe", "hihi", "lol", "heh", "thanks", "ok 👍").forEach {
            assertTrue(it, RoomAck.isAckOnly(it, rosterNames = names.values, ownerName = "Sam"))
        }
    }

    @Test
    fun `a greeting wakes the room instead of hearting the last reply`() {
        val plan = RoomWavePlanner.plan(input("hi").copy(lastAgent = leonie to "Night!"))
        assertTrue(plan.toString(), plan is WavePlan.Wake)
        assertTrue(RoomAck.startsWithGreeting("Hey Sam! How's your night?"))
        assertTrue(RoomAck.startsWithGreeting("good night all"))
        assertFalse(RoomAck.startsWithGreeting("They said hi"))
    }

    // ---- B7: a short real answer is a message ----

    private fun decide(text: String, reason: WakeReason, committed: List<CommittedReply> = emptyList()) =
        RoomCommit.decide(text, false, RoomCommit.judged(RoomWake(leonie, false, reason)), "Leonie Whitfield", names, committed)

    @Test
    fun `a short real answer from someone he asked stays a message`() {
        listOf(WakeReason.HOST, WakeReason.MENTIONED, WakeReason.REPLY, WakeReason.EVERYONE).forEach { reason ->
            listOf("Yes!", "Same", "Exactly", "Да", "Doğru", "👋", "😂").forEach { text ->
                assertEquals("$reason $text", CommitDecision.Post, decide(text, reason))
                assertTrue("$reason $text", RoomCommit.speaks(text, false, RoomWake(leonie, false, reason), "Leonie Whitfield", names))
            }
        }
        assertEquals("an explicit REACT is still a reaction", CommitDecision.React(null, "😂", "react"), decide("REACT 😂", WakeReason.HOST))
        assertEquals(
            "a chime-in's agreement is still a reaction",
            CommitDecision.React(null, RoomCommit.AGREE_EMOJI, "agree"),
            decide("agreed", WakeReason.CHIME),
        )
        assertEquals(CommitDecision.React(null, "🔥", "react"), decide("🔥", WakeReason.WAVE))
    }

    // ---- B9: greetings and short social lines never fold ----

    @Test
    fun `greetings and short social lines never fold as agrees, long near-copies still do`() {
        val strip = names.values + "Sam"
        assertFalse(RoomSimilarity.folds("Hey Sam!", "Hey Sam!", strip))
        assertFalse(RoomSimilarity.folds("Hey Sam! How's your night going?", "Hey Sam! How's your night going?", strip))
        assertFalse(RoomSimilarity.folds("Haha same, I'm pretty tired too.", "Haha same, I'm so tired too.", strip))
        assertFalse(RoomSimilarity.folds("Sounds good to me", "Sounds good to me", strip))
        assertFalse(RoomSimilarity.isSemanticRepeat("Hey! Good to see you here tonight.", "Hey, good to see you here tonight!", 0.97, strip))
        assertTrue(
            RoomSimilarity.folds("Qafqaz Riviera is the best pick, right on the lake.", "Qafqaz Riviera is the best pick, it is right on the lake."),
        )
        assertTrue("a repeated hand-off request is still caught", RoomSimilarity.isNearDuplicate("check sundays?", "check sundays?"))
        assertEquals(CommitDecision.Post, decide("Hey Sam!", WakeReason.WAVE, listOf(CommittedReply(marianne, Uuid.random(), "Hey Sam!"))))
        assertEquals(
            CommitDecision.Post,
            decide("Hi Sam, good night!", WakeReason.EVERYONE, listOf(CommittedReply(marianne, Uuid.random(), "Hi Sam, good night!"))),
        )
    }

    // ---- G2: a reaction lands on the message it reacts to ----

    @Test
    fun `a reaction to his message lands on his message, not the lead's answer`() {
        val members = mapOf(leonie to "Leonie Whitfield", vera to "Vera")
        val takes = RoomSelector.parseTakes(
            """[{"member": "Leonie Whitfield", "react": "👋", "to": "Sam"}, {"member": "Vera", "react": "😂", "to": "Marianne"}]""",
            members,
            ownerName = "Sam",
        )
        assertEquals(MemberTake.React("👋", toOwner = true), takes[leonie])
        assertEquals(MemberTake.React("😂"), takes[vera])
        val after = RoomSelector.afterLead(listOf(leonie, vera), takes)
        assertEquals(setOf(leonie), after.onOwner)
        assertEquals(mapOf(leonie to "👋", vera to "😂"), after.reactions)
        val prompt = RoomSelector.readPrompt(
            "Sam", "hey", "Marianne", "Hey Sam!", emptyList(), listOf(RoomSelector.Candidate("Leonie Whitfield", "", RoomVoice.NORMAL)),
        )
        assertTrue(prompt, prompt.contains("\"to\": \"Sam\""))
    }

    // ---- B3: a failed read is no decision ----

    @Test
    fun `an unreadable read answer decides nothing, an empty list is nobody`() {
        val members = mapOf(leonie to "Leonie Whitfield")
        assertNull(RoomSelector.parseTakesOrNull("Sorry, I can't help with that.", members))
        assertNull(RoomSelector.parseTakesOrNull("""[{"member": "Leo""", members))
        assertEquals(emptyMap<Uuid, MemberTake>(), RoomSelector.parseTakesOrNull("[]", members))
        assertEquals(emptyMap<Uuid, MemberTake>(), RoomSelector.parseTakesOrNull("```json\n[ ]\n```", members))
        assertEquals(
            MemberTake.Add("It books out"),
            RoomSelector.parseTakesOrNull("""[{"member": "Leonie Whitfield", "add": "It books out"}]""", members)?.get(leonie),
        )
    }

    // ---- a host that answers alone never PASSes ----

    @Test
    fun `the host is offered PASS only when another member is due to speak`() {
        fun lead(input: WaveInput) = (RoomWavePlanner.plan(input) as WavePlan.Wake).wakes.single()
        val base = input("what's up")
        assertTrue("the others may chime in after it", lead(base).othersDue)
        assertFalse("over the daily cap", lead(base.copy(capReached = true)).othersDue)
        assertFalse(
            "the others speak only when named",
            lead(base.copy(voiceOf = { if (it == marianne) RoomVoice.NORMAL else RoomVoice.NAMED_ONLY })).othersDue,
        )
        assertFalse("everyone at once, nobody else voiced", lead(base.copy(leadFirst = false, voiceOf = { RoomVoice.NAMED_ONLY })).othersDue)
        listOf(RoomMode.MENTION, RoomMode.HOST_INVITES).forEach { mode ->
            val turn = RoomScheduler.plan("what's up", mode, marianne, listOf(leonie, vera), names).single()
            assertEquals(mode.toString(), WakeReason.HOST, turn.reason)
            assertFalse("taking turns: $mode", turn.othersDue)
        }
    }

    @Test
    fun `a lone host's cue never offers PASS, and a host who passed anyway answers again`() {
        val shared = RoomPreamble.cue(RoomCue(WakeReason.HOST, ownerName = "Sam", leadName = "Marianne", othersDue = true))
        assertTrue(shared, shared.contains("If Sam's message is clearly meant for one of them, answer only PASS and leave it to them."))
        val alone = RoomPreamble.cue(RoomCue(WakeReason.HOST, ownerName = "Sam", leadName = "Marianne"))
        assertFalse(alone, alone.contains("answer only PASS"))
        assertTrue(alone, alone.contains("never answer or speak for any of them"))
        assertTrue(alone, alone.contains("Do not PASS."))
        val again = RoomPreamble.cue(RoomCue(WakeReason.HOST, ownerName = "Sam", leadName = "Marianne", passedAlone = true))
        assertTrue(again, again.contains("nobody else will answer"))
        assertTrue(again, again.contains("Do not PASS."))

        val inputs = RoomTurnInputs(
            conversationId = Uuid.random(),
            speaker = marianne,
            wake = RoomWake(marianne, isLast = false, reason = WakeReason.HOST, othersDue = true),
            hostId = marianne,
            members = roster,
            mode = RoomMode.MENTION,
            names = names,
            ownerName = "Sam",
            wave = true,
        )
        assertTrue(buildRoomPromptContext(inputs)!!.cue!!.contains("answer only PASS and leave it to them"))
        val lone = buildRoomPromptContext(inputs.copy(wake = RoomWake(marianne, isLast = false, reason = WakeReason.HOST)))!!.cue!!
        assertFalse(lone, lone.contains("answer only PASS"))

        val wake = RoomWake(marianne, isLast = false, reason = WakeReason.HOST)
        assertEquals(wake.copy(passedAlone = true), RoomPass.answerAlone(wake))
        assertNull("only once", RoomPass.answerAlone(wake.copy(passedAlone = true)))
        assertNull("others were due", RoomPass.answerAlone(wake.copy(othersDue = true)))
        assertNull("not a host", RoomPass.answerAlone(RoomWake(leonie, isLast = false, reason = WakeReason.CHIME)))
    }

    @Test
    fun `a host who passes hands the lead on, and the heir may pass only if someone is still due`() {
        val waiting = listOf(
            RoomWake(leonie, false, WakeReason.CHIME, addressedBy = marianne),
            RoomWake(vera, false, WakeReason.CHIME, addressedBy = marianne),
        )
        val passed = MemberTurnResult(marianne, RoomWake(marianne, false, WakeReason.HOST, othersDue = true), TurnOutcome.Passed)
        val next = RoomLeadFirst.after(marianne, passed, waiting, null) as RoomLeadFirst.Next.NewLead
        assertEquals(RoomWake(leonie, false, WakeReason.HOST, othersDue = true), next.run.wake)
        val last = RoomLeadFirst.after(marianne, passed, waiting.take(1), null) as RoomLeadFirst.Next.NewLead
        assertEquals(RoomWake(leonie, false, WakeReason.HOST), last.run.wake)
    }

    @Test
    fun `a host taking turns alone that answers PASS answers again, told nobody else will`() = runBlocking {
        val messages = mutableListOf(UIMessage.user("hey"))
        val seen = mutableListOf<RoomWake>()
        val passes = mutableListOf<Uuid>()
        val hooks = RoomRoundRunner.Hooks(
            speak = { wake ->
                seen += wake
                messages += said(wake.member, if (wake.passedAlone || wake.member != marianne) "Hey Sam!" else "PASS")
                true
            },
            transcript = { messages.toList() },
            onPass = { wake -> passes += wake.member },
            discard = { messages.removeAt(messages.lastIndex) },
        )
        val outcome = RoomRoundRunner().run(listOf(RoomWake(marianne, isLast = true, reason = WakeReason.HOST)), hooks)
        assertEquals(listOf(false, true), seen.map { it.passedAlone })
        assertEquals(listOf(marianne), outcome.spoke)
        assertTrue(outcome.passed.isEmpty())
        assertTrue(passes.isEmpty())
        assertEquals(listOf("hey", "Hey Sam!"), messages.map { it.toText() })

        // With someone still planned after it, its PASS is a pass.
        messages.retainAll { it.role == MessageRole.USER }
        seen.clear()
        val shared = RoomRoundRunner().run(
            listOf(RoomWake(marianne, isLast = false, reason = WakeReason.HOST), RoomWake(leonie, isLast = true, reason = WakeReason.MENTIONED)),
            hooks,
        )
        assertEquals(listOf(marianne), shared.passed)
        assertEquals(listOf(marianne, leonie), seen.map { it.member })
    }

    // ---- B14: his quick burst is one message ----

    @Test
    fun `his quick burst reads as one message, a reply or a pause between them splits it`() {
        val hey = UIMessage.user("hey").copy(createdAt = t(0))
        val leoni = UIMessage.user("Leoni?").copy(createdAt = t(3))
        assertEquals(listOf(hey, leoni), RoomBurst.of(listOf(hey, leoni), 1))
        assertEquals("hey\nLeoni?", RoomBurst.text(RoomBurst.of(listOf(hey, leoni), 1)))
        // A host turn dropped before it showed words leaves at most a blank message.
        assertEquals(listOf(hey, leoni), RoomBurst.of(listOf(hey, said(marianne, "", at = 1), leoni), 2))
        assertEquals(listOf(leoni), RoomBurst.of(listOf(hey, said(marianne, "Hey!", at = 1), leoni), 2))
        val late = leoni.copy(createdAt = t(30))
        assertEquals(listOf(late), RoomBurst.of(listOf(hey, late), 1))
        val whisper = hey.copy(annotations = listOf(UIMessageAnnotation.RoomTurn(RoomProjection.WHISPER_REASON, addressedBy = leonie.toString())))
        assertEquals(listOf(leoni), RoomBurst.of(listOf(whisper, leoni), 1))
        // The burst names her, so Leonie answers it, not the host.
        val plan = RoomWavePlanner.plan(input(RoomBurst.text(listOf(hey, leoni)))) as WavePlan.Wake
        assertEquals(leonie, plan.wakes.single().member)
    }

    // ---- A7: a swipe-reply quotes the message he replied to ----

    @Test
    fun `a swipe-reply records and quotes the message he replied to`() {
        val old = said(leonie, "Let's do the lake on Sunday")
        val latest = said(leonie, "Night all")
        val tag = RoomProjection.ownerTag(leonie, whisper = false, hearOut = false, replyToMessage = old.id)!!
        assertEquals(old.id.toString(), tag.target)
        val mine = UIMessage.user("which lake?").copy(annotations = listOf(tag))
        val messages = listOf(old, latest, mine)
        assertEquals("Let's do the lake on Sunday", RoomProjection.repliedText(mine, messages, leonie))
        val untargeted = UIMessage.user("?").copy(annotations = listOf(RoomProjection.ownerTag(leonie, false, false)!!))
        assertEquals("no message recorded: her latest", "Night all", RoomProjection.repliedText(untargeted, messages, leonie))
        val projected = RoomProjection.project(messages, selfId = vera, hostId = marianne, names = names, ownerName = "Sam")
        assertTrue(
            projected.last().toText(),
            projected.last().toText().startsWith("<msg from=\"Sam\" reply-to=\"Leonie Whitfield\" quote=\"Let's do the lake on Sunday\">"),
        )
    }

    // ---- D5: reactions and passes are part of everyone's history ----

    private fun reacted(message: UIMessage, vararg reactions: Reaction) =
        message.copy(annotations = message.annotations + UIMessageAnnotation.Reactions(reactions.toList()))

    @Test
    fun `reactions and passes show briefly in every member's history`() {
        val hey = reacted(UIMessage.user("hey"), Reaction("👋", leonie.toString()), Reaction("", vera.toString(), kind = RoomPass.REACTION_KIND))
        val answer = reacted(
            said(marianne, "Hey Sam!"),
            Reaction("😂", leonie.toString()),
            Reaction(RoomCommit.AGREE_EMOJI, vera.toString(), kind = "dup", messageId = Uuid.random().toString()),
            Reaction("❤️", "owner", kind = "ack"),
        )
        val history = listOf(hey, answer, UIMessage.user("how's everyone?"))
        fun seen(self: Uuid) = RoomProjection.project(history, selfId = self, hostId = marianne, names = names, ownerName = "Sam").map { it.toText() }

        val forVera = seen(vera)
        assertEquals(3, forVera.size)
        assertTrue(forVera[0], forVera[0].endsWith("</msg>\n(Leonie Whitfield reacted 👋, you passed)\n"))
        assertTrue(forVera[1], forVera[1].endsWith("</msg>\n(Leonie Whitfield reacted 😂, you agreed)\n"))
        val forMarianne = seen(marianne)
        assertEquals(4, forMarianne.size)
        assertTrue(forMarianne[0], forMarianne[0].endsWith("</msg>\n(Leonie Whitfield reacted 👋, Vera passed)\n"))
        assertEquals("Hey Sam!", forMarianne[1])
        assertEquals("(on your message above: Leonie Whitfield reacted 😂, Vera agreed)\n", forMarianne[2])

        // Taking turns, a pass is a marker in the transcript: it becomes the same short note.
        val turns = RoomProjection.project(
            listOf(UIMessage.user("anyone?"), RoomPass.marker(vera), RoomPass.failureMarker(leonie)),
            selfId = marianne, hostId = marianne, names = names, ownerName = "Sam",
        ).map { it.toText() }
        assertEquals(listOf("<msg from=\"Sam\">\nanyone?\n</msg>\n", "(Vera passed)\n"), turns)
    }
}
