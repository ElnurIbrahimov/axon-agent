package me.rerere.rikkahub.room

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * B2, reactions within a second: after the lead's answer ONE fast call says, for each other
 * member, an emoji, one line to add, or nothing. Only a member with a line gets a real turn; the
 * others never look busy. Replaces the pick and the PASS calls of a lead-first round.
 */
class RoomReadAfterLeadTest {

    private val marianne = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001")
    private val rex = Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002")
    private val juno = Uuid.parse("cccccccc-0000-0000-0000-000000000003")
    private val ana = Uuid.parse("eeeeeeee-0000-0000-0000-000000000005")
    private val members = mapOf(rex to "Rex", juno to "Juno", ana to "Ana")
    private val chimeIns = listOf(rex, juno, ana)

    // ---- reading the answer ----

    @Test
    fun `a clean answer - an emoji, a line, and nothing for whoever is left out`() {
        val takes = RoomSelector.parseTakes(
            """[{"member": "Rex", "react": "👍"}, {"member": "Juno", "add": "It books out by May, so book this week."}]""",
            members,
        )
        assertEquals(mapOf(rex to MemberTake.React("👍"), juno to MemberTake.Add("It books out by May, so book this week.")), takes)
        assertEquals("the call's order is kept", listOf(rex, juno), takes.keys.toList())
    }

    @Test
    fun `a fenced, wrapped or chatty answer still reads, names in any case, with @, or by id`() {
        val fenced = "Sure! Here you go:\n```json\n{\"takes\": [{\"member\": \"@rex\", \"react\": \"🤔\"}, {\"member\": \"$juno\", \"add\": \"Check Saturday.\"}]}\n```\nHope that helps."
        assertEquals(
            mapOf(rex to MemberTake.React("🤔"), juno to MemberTake.Add("Check Saturday.")),
            RoomSelector.parseTakes(fenced, members),
        )
        assertEquals("a single entry, not in a list", mapOf(ana to MemberTake.React("❤️")), RoomSelector.parseTakes("""{"member":" ANA ","react":"❤️"}""", members))
    }

    @Test
    fun `a partial answer keeps every entry it finished`() {
        // Cut off by the token limit in the middle of the second entry.
        val cut = """[{"member": "Rex", "react": "👍"}, {"member": "Juno", "add": "It books out by"""
        assertEquals(mapOf(rex to MemberTake.React("👍")), RoomSelector.parseTakes(cut, members))
        assertEquals(
            "entries for some members only: the rest get nothing",
            setOf(juno),
            RoomSelector.parseTakes("""[{"member": "Juno", "add": "Bring cash."}]""", members).keys,
        )
    }

    @Test
    fun `garbage, an empty list and malformed entries give nothing`() {
        listOf(
            "",
            "Rex should react and Juno should add something.",
            "[]",
            "{}",
            """{"answer": ["Rex"]}""",
            """[{"member": "Rex"}]""",
            """[{"member": "Rex", "react": ""}, {"member": "Juno", "add": "   "}]""",
            """[{"member": "Rex", "react": "thumbs up"}]""",
            """[{"member": "Rex", "react": "👍👎"}]""",
            """[{"member": 7, "add": "x"}, {"who": "Juno", "add": "Bring cash."}]""",
            "[{\"member\": \"Rex\", \"add\": \"unterminated",
        ).forEach { raw -> assertEquals(raw, emptyMap<Uuid, MemberTake>(), RoomSelector.parseTakes(raw, members)) }
    }

    @Test
    fun `members not in the room, and the lead itself, are ignored`() {
        val takes = RoomSelector.parseTakes(
            """[{"member": "Bob", "add": "I would go to Sheki."}, {"member": "Marianne", "react": "👍"}, {"member": "Rex", "react": "😂"}]""",
            members,
        )
        assertEquals(mapOf(rex to MemberTake.React("😂")), takes)
    }

    @Test
    fun `a member named twice keeps its first take, and a line beats an emoji in one entry`() {
        val takes = RoomSelector.parseTakes(
            """[{"member": "Rex", "react": "👍"}, {"member": "rex", "add": "Actually, book now."}, {"member": "Juno", "react": "🤔", "add": "Prices double in June."}]""",
            members,
        )
        assertEquals(mapOf(rex to MemberTake.React("👍"), juno to MemberTake.Add("Prices double in June.")), takes)
        assertEquals(
            "an unusable first entry does not block a usable one",
            mapOf(rex to MemberTake.Add("Book now.")),
            RoomSelector.parseTakes("""[{"member": "Rex", "react": "yes"}, {"member": "Rex", "add": "Book now."}]""", members),
        )
    }

    @Test
    fun `a line stays one line - no handing off, no tags, kept short`() {
        val long = "word ".repeat(80)
        val take = RoomSelector.parseTakes(
            """[{"member": "Rex", "add": "Ask @Juno\nabout <b>Saturday</b>"}, {"member": "Juno", "add": "$long"}]""",
            members,
        )
        assertEquals(MemberTake.Add("Ask Juno about Saturday"), take[rex])
        val line = (take[juno] as MemberTake.Add).line
        assertTrue(line, line.length <= 141)
    }

    @Test
    fun `push back is its own verb - it beats an add or an emoji in one entry, and stays one line`() {
        val takes = RoomSelector.parseTakes(
            """[{"member": "Rex", "push_back": "The Alfama is loud at night."}, """ +
                """{"member": "Juno", "add": "Book this week.", "push back": "Too pricey in June."}, """ +
                """{"member": "Ana", "react": "🤔", "pushback": "Ask @Rex\nfirst"}]""",
            members,
        )
        assertEquals(
            mapOf(
                rex to MemberTake.PushBack("The Alfama is loud at night."),
                juno to MemberTake.PushBack("Too pricey in June."),
                ana to MemberTake.PushBack("Ask Rex first"),
            ),
            takes,
        )
        assertEquals(
            "the other spelling reads too, and an empty push back leaves the add",
            mapOf(rex to MemberTake.PushBack("Book later."), juno to MemberTake.Add("Bring cash.")),
            RoomSelector.parseTakes("""[{"member": "Rex", "push-back": "Book later."}, {"member": "Juno", "push_back": " ", "add": "Bring cash."}]""", members),
        )
        assertEquals(emptyMap<Uuid, MemberTake>(), RoomSelector.parseTakes("""[{"member": "Rex", "push_back": ""}]""", members))
    }

    @Test
    fun `a push back gets a real turn like an add, under the same cap, and is marked for the lead's comeback`() {
        val read = RoomSelector.afterLead(
            chimeIns,
            linkedMapOf(rex to MemberTake.PushBack("Too loud at night."), juno to MemberTake.Add("Book now."), ana to MemberTake.PushBack("Too pricey.")),
        )
        assertEquals(mapOf(rex to "Too loud at night.", juno to "Book now."), read.adds)
        assertEquals("only a push back under the cap can draw a comeback", setOf(rex), read.pushBacks)
        assertEquals("past the cap: a raised hand with its line", mapOf(ana to "Too pricey."), read.heldBack)
        assertTrue(read.quiet.isEmpty())
        val next = RoomLeadFirst.after(marianne, spoke, waiting, read.adds) as RoomLeadFirst.Next.Chime
        assertEquals("a push back is a chime-in with its line, like an add", setOf(juno, rex), next.runs.map { it.wake.member }.toSet())
        assertEquals("Too loud at night.", next.runs.single { it.wake.member == rex }.note)
        assertTrue(next.runs.all { it.wake.reason == WakeReason.CHIME })
    }

    @Test
    fun `an emoji is stored plain, so a toned or selector thumbs-up counts as agreement`() {
        val toned = "👍🏽" // thumbs-up, medium skin tone
        val selector = "👍️" // thumbs-up + emoji selector
        val heart = "❤️" // heart + emoji selector
        assertEquals(RoomCommit.AGREE_EMOJI, EmojiText.reaction(toned))
        assertEquals(RoomCommit.AGREE_EMOJI, EmojiText.reaction(selector))
        assertEquals("a heart keeps the selector it needs to draw as an emoji", heart, EmojiText.reaction(heart))
        assertEquals(heart, EmojiText.reaction("❤"))
        assertEquals(
            mapOf(rex to MemberTake.React(RoomCommit.AGREE_EMOJI), juno to MemberTake.React(heart)),
            RoomSelector.parseTakes("""[{"member": "Rex", "react": "$toned"}, {"member": "Juno", "react": "$heart"}]""", members),
        )
    }

    // ---- who gets a real turn ----

    @Test
    fun `only members with a line get a turn, at most two - the rest react, wait with a raised hand, or sit out`() {
        val takes = linkedMapOf<Uuid, MemberTake>(
            juno to MemberTake.Add("Prices double in June."),
            rex to MemberTake.React("👍"),
        )
        val read = RoomSelector.afterLead(chimeIns, takes)
        assertEquals(mapOf(juno to "Prices double in June."), read.adds)
        assertEquals(mapOf(rex to "👍"), read.reactions)
        assertEquals(listOf(ana), read.quiet)
        assertTrue(read.heldBack.isEmpty())

        val many = RoomSelector.afterLead(
            chimeIns,
            linkedMapOf(
                ana to MemberTake.Add("Bring cash."),
                rex to MemberTake.Add("Book now."),
                juno to MemberTake.Add("Prices double in June."),
            ),
        )
        assertEquals("the cap keeps a six-member room from exploding", RoomSelector.MAX_ADDS, many.adds.size)
        assertEquals(listOf(ana, rex), many.adds.keys.toList())
        assertEquals("past the cap: a raised hand with its line, no call", mapOf(juno to "Prices double in June."), many.heldBack)
        assertTrue(many.quiet.isEmpty())
    }

    @Test
    fun `the member who remembers most keeps its line under the cap`() {
        val read = RoomSelector.afterLead(
            chimeIns,
            linkedMapOf(
                rex to MemberTake.Add("Book now."),
                juno to MemberTake.Add("Prices double in June."),
                ana to MemberTake.Add("You said you hate early flights."),
            ),
            privateHits = mapOf(ana to 2, rex to 1),
        )
        assertEquals(listOf(ana, rex), read.adds.keys.toList())
        assertEquals(setOf(juno), read.heldBack.keys)
    }

    @Test
    fun `nothing readable - everyone sits out, nobody gets a call`() {
        val read = RoomSelector.afterLead(chimeIns, emptyMap())
        assertTrue(read.adds.isEmpty())
        assertTrue(read.reactions.isEmpty())
        assertEquals(chimeIns, read.quiet)
    }

    private val leadAnswer = Uuid.parse("dddddddd-0000-0000-0000-000000000004")
    private val spoke = MemberTurnResult(marianne, RoomWake(marianne, isLast = false, reason = WakeReason.HOST), TurnOutcome.Spoke, leadAnswer, "Riviera.")
    private val waiting = listOf(
        RoomWake(juno, isLast = false, reason = WakeReason.CHIME, addressedBy = marianne),
        RoomWake(rex, isLast = false, reason = WakeReason.CHIME, addressedBy = marianne),
        RoomWake(ana, isLast = false, reason = WakeReason.CHIME, addressedBy = marianne),
    )

    @Test
    fun `after the lead, a real call goes only to a member with a line, which carries the line as its intent`() {
        val read = RoomSelector.afterLead(chimeIns, linkedMapOf(juno to MemberTake.Add("Prices double in June."), rex to MemberTake.React("👍")))
        val next = RoomLeadFirst.after(marianne, spoke, waiting, read.adds) as RoomLeadFirst.Next.Chime
        assertEquals(listOf(juno), next.runs.map { it.wake.member })
        val run = next.runs.single()
        assertEquals(WakeReason.CHIME, run.wake.reason)
        assertEquals("Prices double in June.", run.note)
        assertEquals(RoomReplyLength.SIDE, RoomReplyLength.of(run.wake.reason))
        assertEquals(leadAnswer, run.hopSource)

        assertEquals("nobody has a line: nobody else runs", RoomLeadFirst.Next.Done, RoomLeadFirst.after(marianne, spoke, waiting, emptyMap()))
        val named = listOf(RoomWake(ana, isLast = false, reason = WakeReason.MENTIONED, addressedBy = marianne)) + waiting.take(1)
        val withNamed = RoomLeadFirst.after(marianne, spoke, named, emptyMap()) as RoomLeadFirst.Next.Chime
        assertEquals("a member he named answers whatever the call said", listOf(ana), withNamed.runs.map { it.wake.member })
        assertNull(withNamed.runs.single().note)
    }

    @Test
    fun `the call runs only after an answer with a chime-in waiting, and a member he named never waits on it`() {
        assertTrue(RoomLeadFirst.readsAfter(reads = true, result = spoke, waiting = waiting, lead = marianne))
        assertFalse("the setting off", RoomLeadFirst.readsAfter(reads = false, result = spoke, waiting = waiting, lead = marianne))
        listOf(TurnOutcome.Passed, TurnOutcome.Reacted, TurnOutcome.Parked, TurnOutcome.Stopped, TurnOutcome.Failed(null)).forEach { outcome ->
            assertFalse(outcome.toString(), RoomLeadFirst.readsAfter(true, spoke.copy(outcome = outcome), waiting, marianne))
        }
        val namedOnly = listOf(RoomWake(ana, isLast = false, reason = WakeReason.MENTIONED, addressedBy = marianne))
        assertFalse("nobody to read for", RoomLeadFirst.readsAfter(true, spoke, namedOnly, marianne))

        val mixed = namedOnly + waiting.take(2)
        assertEquals("he named Ana: she goes before the call is back", namedOnly, RoomLeadFirst.beforeRead(mixed))
        val first = RoomLeadFirst.after(marianne, spoke, RoomLeadFirst.beforeRead(mixed), lines = null) as RoomLeadFirst.Next.Chime
        assertEquals(listOf(ana), first.runs.map { it.wake.member })
        assertTrue(RoomLeadFirst.beforeRead(waiting).isEmpty())
    }

    @Test
    fun `a chime-in given a line that then says nothing waits as a raised hand with its line`() {
        val chime = RoomWake(juno, isLast = false, reason = WakeReason.CHIME, addressedBy = marianne)
        assertEquals(TurnOutcome.RaisedHand("Prices double in June."), RoomLeadFirst.silence(chime, "Prices double in June."))
        assertEquals("no line: a plain pass", TurnOutcome.Passed, RoomLeadFirst.silence(chime, null))
        val reply = RoomWake(juno, isLast = false, reason = WakeReason.REPLY)
        assertEquals("a reply's note is his quote, not a line", TurnOutcome.Passed, RoomLeadFirst.silence(reply, "Which one?"))
    }

    @Test
    fun `no reading (no fast model, or the setting off) - everyone waiting reads the answer, as before`() {
        val next = RoomLeadFirst.after(marianne, spoke, waiting, lines = null) as RoomLeadFirst.Next.Chime
        assertEquals(listOf(juno, rex, ana), next.runs.map { it.wake.member })
        assertTrue(next.runs.all { it.note == null })
    }

    // ---- presence: no ghosts ----

    @Test
    fun `presence never shows a member without a line as working`() {
        val before = RoomPresence(
            phase = RoundPhase.HOPS,
            members = mapOf(marianne to MemberPresence(MemberState.DONE, messageIds = listOf(leadAnswer))),
        )
        val read = AfterLead(
            adds = mapOf(juno to "Prices double in June."),
            reactions = mapOf(rex to "👍"),
            heldBack = mapOf(ana to "Bring cash."),
        )
        val after = before.read(read, nowMs = 1_000)
        assertEquals(MemberState.REACTED, after.members.getValue(rex).state)
        assertEquals(MemberState.PASSED, after.members.getValue(ana).state)
        assertEquals("Bring cash.", after.raisedHands[ana])
        assertNull("the member with a line waits for its own turn to show anything", after.members[juno])
        listOf(rex, ana).forEach { id ->
            val p = after.members.getValue(id)
            assertFalse(p.live)
            assertFalse(p.state == MemberState.WRITING || p.state == MemberState.QUEUED)
        }
        assertTrue(after.pendingMembers.isEmpty())
        assertTrue(after.streamingMessageIds.isEmpty())

        val quiet = before.read(AfterLead(quiet = listOf(rex, ana)), nowMs = 1_000)
        assertEquals("they stayed quiet: on offer once the round ends", setOf(rex, ana), quiet.skippedMembers.toSet())
        assertTrue(quiet.members.values.none { it.live })
    }

    @Test
    fun `a pass or an emoji being written never reads as writing`() {
        fun said(text: String) = listOf(UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text(text))))
        assertEquals(MemberState.THINKING, RoomVisibility.phaseOf(said("PASS")).first)
        assertEquals(MemberState.THINKING, RoomVisibility.phaseOf(said("PASS: the museum is closed on Mondays")).first)
        assertEquals(MemberState.THINKING, RoomVisibility.phaseOf(said("REACT 👍")).first)
        assertEquals(MemberState.THINKING, RoomVisibility.phaseOf(said("👍")).first)
        assertEquals(MemberState.WRITING, RoomVisibility.phaseOf(said("It books out by May, so book this week.")).first)
        // A sub-agent's own card holds nothing back: any words are writing.
        assertEquals(MemberState.WRITING, RoomVisibility.phaseOf(said("Skipping the cache."), mayPass = false).first)
        assertEquals(MemberState.WRITING, RoomVisibility.phaseOf(said("Done."), mayPass = false).first)
        assertEquals(MemberState.THINKING, RoomVisibility.phaseOf(said("   "), mayPass = false).first)
    }

    // ---- the prompts ----

    @Test
    fun `the call reads the lead's answer and each other member's role, and asks for strict JSON`() {
        val prompt = RoomSelector.readPrompt(
            ownerName = "Sam",
            message = "Where should we stay in Lisbon?",
            leadName = "Marianne",
            leadAnswer = "Try the Memmo Alfama.",
            recent = listOf("Sam" to "We land on Friday"),
            candidates = listOf(
                RoomSelector.Candidate("Rex", "travel and bookings", RoomVoice.NORMAL),
                RoomSelector.Candidate("Juno", "budget", RoomVoice.QUIET, privateHits = 2),
            ),
        )
        assertTrue(prompt, prompt.contains("Marianne's answer:\nTry the Memmo Alfama."))
        assertTrue(prompt, prompt.contains("Sam's message:\nWhere should we stay in Lisbon?"))
        assertTrue(prompt, prompt.contains("- Rex: travel and bookings"))
        assertTrue(prompt, prompt.contains("- Juno: budget (quiet) (remembers)"))
        assertTrue(prompt, prompt.contains("Sam: We land on Friday"))
        assertTrue(prompt, prompt.contains("at most ${RoomSelector.MAX_ADDS}"))
        assertTrue(prompt, prompt.contains("{\"member\": \"<name>\", \"react\": \"<one emoji>\"}"))
        assertTrue(prompt, prompt.contains("{\"member\": \"<name>\", \"add\": \"<one line>\"}"))
        assertTrue(prompt, prompt.contains("{\"member\": \"<name>\", \"push_back\": \"<one line>\"}"))
        assertTrue(prompt, prompt.contains("- push back: it disagrees with Marianne, for a reason."))
        assertTrue(prompt, prompt.contains("at most ${RoomSelector.MAX_ADDS} add or push back"))
        assertFalse("disagreeing is its own verb now, not an add", prompt.contains("or it disagrees with Marianne"))
        assertFalse("the lead is not asked about itself", prompt.contains("- Marianne"))
    }

    @Test
    fun `a member with a line is asked to say it, not to pass or react`() {
        val text = RoomPreamble.cue(
            RoomCue(WakeReason.CHIME, ownerName = "Sam", leadName = "Marianne", addressedByName = "Marianne", note = "Prices double in June.")
        )
        assertTrue(text, text.contains("Marianne answered above. You have one thing to add: \"Prices double in June.\""))
        assertTrue(text, text.contains("Do not PASS."))
        assertFalse(text, text.contains("REACT"))
        assertFalse(text, text.contains("PASS is allowed"))
        val plain = RoomPreamble.cue(RoomCue(WakeReason.CHIME, ownerName = "Sam", leadName = "Marianne", addressedByName = "Marianne"))
        assertTrue("no line (no reading): the open chime-in as before", plain.contains("PASS is allowed"))
    }

    // ---- the pick is gone from lead-first rounds ----

    @Test
    fun `lead first never picks - the pick is left to everyone-at-once rounds`() {
        val roster = listOf(marianne, rex, juno)
        val names = mapOf(marianne to "Marianne", rex to "Rex", juno to "Juno")
        fun plan(text: String, leadFirst: Boolean, voices: Map<Uuid, RoomVoice> = emptyMap()) = RoomWavePlanner.plan(
            WaveInput(text = text, members = roster, hostId = marianne, names = names, ownerName = "Sam", voiceOf = { voices[it] ?: RoomVoice.NORMAL }, leadFirst = leadFirst)
        ) as WavePlan.Wake
        assertTrue(RoomWavePlanner.pickCandidates(plan("Where should we stay?", leadFirst = true)).isEmpty())
        assertEquals(roster, RoomWavePlanner.pickCandidates(plan("Where should we stay?", leadFirst = false)))
        val namedOnlyHost = plan("Where should we stay?", leadFirst = true, voices = mapOf(marianne to RoomVoice.NAMED_ONLY))
        assertEquals("the first member who speaks unasked leads at once", rex, namedOnlyHost.wakes.single().member)
        assertTrue(RoomWavePlanner.pickCandidates(namedOnlyHost).isEmpty())
    }

    // ---- carried: a parked member carries on ----

    @Test
    fun `a member that waited on his OK and carried on no longer holds the closing line`() {
        val anchor = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("Send Rex's note")))
        val lead = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("Sent.")), speakerId = marianne)
        val parked = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("Booked it.")), speakerId = rex)
        val messages = listOf(anchor, lead, parked)
        val record = RoomRoundRecord(
            anchorId = anchor.id.toString(),
            outcomes = listOf(RoomMemberOutcome(marianne.toString(), "spoke"), RoomMemberOutcome(rex.toString(), "parked")),
        )
        assertNull("parked: no line yet", RoomRoundSummary.of(record, messages, marianne))

        val resumed = record.resumed(rex, parked.id, "spoke", messages)
        assertEquals("spoke", resumed.outcomes.single { it.member == rex.toString() }.outcome)
        assertTrue(RoomRoundSummary.of(resumed, messages, marianne) != null)
        assertEquals("failed", record.resumed(rex, parked.id, "failed", messages).outcomes.single { it.member == rex.toString() }.outcome)
        assertEquals("passed", record.resumed(rex, parked.id, "passed", messages).outcomes.single { it.member == rex.toString() }.outcome)

        val later = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("and now?")))
        val older = record.copy(anchorId = later.id.toString())
        assertEquals("a message from an earlier round leaves this record alone", older, older.resumed(rex, parked.id, "spoke", messages + later))
        assertEquals("a member that was not parked is left alone", record, record.resumed(marianne, lead.id, "failed", messages))
    }
}
