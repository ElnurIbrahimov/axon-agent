package me.rerere.rikkahub.room

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * Silence in a room.
 *
 * Every room turn may call `room_pass` (with an emoji to react instead): no bubble, only a pass or
 * a reaction. The PASS word stays as a safety net for a model that writes it: where the turn may
 * stay quiet (the floor was open to it, a colleague asked) the word is silence; a member the owner
 * addressed is never asked to stay quiet, so its "Pass." to a real question stays an answer: the
 * bug the old `<silent/>` token was invented for. `PASS: <one line>`, the older raised hand, is a
 * plain pass.
 */
class RoomPassTest {

    private val writer = Uuid.parse("cccccccc-0000-0000-0000-000000000003")

    private fun toolReply() = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(UIMessagePart.Tool(toolCallId = "c1", toolName = "web_search", input = "{}")),
        speakerId = writer,
    )

    private fun reply(text: String) = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = if (text.isEmpty()) emptyList() else listOf(UIMessagePart.Text(text)),
        speakerId = writer,
    )

    /** A turn that called room_pass with [input], after [before]. */
    private fun passing(input: String = "{}", before: List<UIMessagePart> = emptyList()) = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = before + UIMessagePart.Tool(toolCallId = "p1", toolName = ROOM_PASS_TOOL, input = input),
        speakerId = writer,
    )

    private fun said(text: String) = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text(text)))

    private fun silence(text: String, offered: Boolean, selfName: String = "") = RoomPass.isSilence(text, selfName, offered)

    @Test
    fun `an addressed member's Pass is an answer`() {
        assertFalse(silence("Pass.", offered = false))
        assertFalse(silence("Pass", offered = false))
        assertFalse(silence("PASS: the museum is closed", offered = false))
        assertFalse(silence("Skip it.", offered = false))
    }

    @Test
    fun `a bare uppercase PASS, an empty reply and the old token are silence even where it was not offered`() {
        listOf("PASS", "**PASS**", "PASS.", "", "   ", "<silent/>", "**<silent/>**").forEach {
            assertTrue("'$it'", silence(it, offered = false))
        }
        assertTrue(silence("**<silent/>**", offered = true))
    }

    @Test
    fun `a host that may leave it to the others is judged as offered`() {
        val host = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001")
        val names = mapOf(host to "Marianne", writer to "Leonie")
        val offered = RoomWake(host, isLast = false, reason = WakeReason.HOST, othersDue = true)
        assertTrue(offered.passOffered)
        assertFalse("answering alone", offered.copy(othersDue = false).passOffered)
        assertFalse("its second try", offered.copy(passedAlone = true).passOffered)
        assertEquals(CommitDecision.Silent, RoomCommit.decide("Pass.", false, offered, "Marianne", names, emptyList()))
        assertEquals(
            "an older raised hand is a plain pass",
            CommitDecision.Silent,
            RoomCommit.decide("PASS: Leonie knows this better", false, offered, "Marianne", names, emptyList()),
        )
        assertEquals(
            "alone, his Pass. is an answer",
            CommitDecision.Post,
            RoomCommit.decide("Pass.", false, offered.copy(othersDue = false), "Marianne", names, emptyList()),
        )
    }

    @Test
    fun `where PASS is offered, decorated forms are silence`() {
        listOf("PASS", "Pass.", "**Pass.**", "`PASS`", "pass!", "[PASS]", "> PASS", "- PASS").forEach {
            assertTrue(it, silence(it, offered = true))
        }
    }

    @Test
    fun `where PASS is offered, only the whole word is silence and a held-back line needs the capitals`() {
        listOf("Pass - I would rather not say", "Skip", "pass: fine by me", "pass\nthe ferry is quicker").forEach {
            assertFalse(it, silence(it, offered = true))
        }
        assertTrue(silence("PASS: fine by me", offered = true))
    }

    @Test
    fun `PASS with one short line is still a pass`() {
        listOf("PASS: museum is closed Mondays", "PASS — I'd drive instead", "PASS (I'd drive instead)", "PASS\nworth checking the ferry").forEach {
            assertTrue(it, silence(it, offered = true))
        }
    }

    @Test
    fun `a long text after PASS is an answer`() {
        assertFalse(silence("PASS: " + "word ".repeat(80), offered = true))
        assertFalse(silence("PASS\n" + "word ".repeat(80), offered = true))
    }

    @Test
    fun `the speaker's own leaked label does not hide a pass`() {
        assertTrue(silence("Rex: PASS", offered = true, selfName = "Rex"))
        assertTrue(silence("[Rex] PASS", offered = true, selfName = "Rex"))
        assertFalse("a colleague's label is not the speaker's", silence("Juno: PASS", offered = true, selfName = "Rex"))
    }

    @Test
    fun `prose is never silence`() {
        assertFalse(silence("I would pass on that hotel.", offered = true))
        assertFalse(silence("Passport is ready.", offered = true))
    }

    @Test
    fun `a turn that ran a tool always posts, whatever it wrote`() {
        val names = mapOf(writer to "Leonie")
        val wave = RoomWake(writer, isLast = false, reason = WakeReason.WAVE)
        assertEquals(CommitDecision.Post, RoomCommit.decide("PASS", true, wave, "Leonie", names, emptyList()))
        assertEquals(CommitDecision.Post, RoomCommit.decide("", true, wave, "Leonie", names, emptyList()))
    }

    @Test
    fun `a marker is attributable and carries no content`() {
        val marker = RoomPass.marker(writer)
        assertEquals(writer, marker.speakerId)
        assertTrue(marker.parts.isEmpty())
        assertTrue(RoomPass.isMarker(marker))
        assertTrue(RoomPass.isDropped(marker))
    }

    @Test
    fun `the rules name the tool, and keep the word for a model without tools`() {
        val rules = RoomPreamble.build(
            self = writer,
            roster = listOf(RoomMemberCard(writer, "Writer"), RoomMemberCard(Uuid.random(), "Host", isLead = true)),
            ownerName = "Sam",
        )
        assertTrue(rules, rules.contains("call $ROOM_PASS_TOOL and write nothing"))
        assertTrue(rules, rules.contains("If you cannot call tools, answer only ${RoomPreamble.PASS_WORD} instead."))
        assertTrue(silence(RoomPreamble.PASS_WORD, offered = true))
        val chat = RoomPreamble.build(
            self = writer,
            roster = listOf(RoomMemberCard(writer, "Leonie"), RoomMemberCard(Uuid.random(), "Marianne", isLead = true)),
            ownerName = "Dana",
            social = true,
        )
        assertTrue(chat, chat.contains("call $ROOM_PASS_TOOL and write nothing; if an emoji says it all, give it in react."))
        assertTrue(chat, chat.contains("Without tools, reply with just ${RoomPreamble.PASS_WORD}."))
    }

    // ---- room_pass: staying quiet without writing ----

    @Test
    fun `the tool is the room's own, never behind a search, and changes nothing`() = runBlocking {
        val tool = roomPassTool()
        assertEquals(ROOM_PASS_TOOL, tool.name)
        assertTrue("always exposed in a room", ROOM_PASS_TOOL in ROOM_TOOL_NAMES)
        assertFalse(tool.needsApproval(JsonObject(emptyMap())))
        val schema = tool.parameters() as InputSchema.Obj
        assertEquals(setOf("react"), schema.properties.keys)
        assertTrue("the emoji is optional", schema.required.isNullOrEmpty())
        val out = tool.execute(JsonObject(emptyMap())).single() as UIMessagePart.Text
        assertEquals("""{"ok":true}""", out.text)
    }

    @Test
    fun `a room_pass call is a pass, with its emoji when it gave one`() {
        assertEquals(RoomPass.Call(), RoomPass.call(listOf(passing())))
        assertEquals(RoomPass.Call("👍"), RoomPass.call(listOf(passing("""{"react":"👍"}"""))))
        assertEquals("the first of several", RoomPass.Call("😂"), RoomPass.call(listOf(passing("""{"react":"😂🎉"}"""))))
        assertEquals("words are no reaction", RoomPass.Call(), RoomPass.call(listOf(passing("""{"react":"thumbs up"}"""))))
        assertEquals("arguments it cannot read", RoomPass.Call(), RoomPass.call(listOf(passing("{react"))))
        assertEquals(null, RoomPass.call(listOf(reply("PASS"), toolReply())))
    }

    @Test
    fun `the room reads a room_pass call as quiet, or its emoji where a reaction can land`() {
        val host = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001")
        val leadAnswer = Uuid.parse("dddddddd-0000-0000-0000-000000000004")
        val names = mapOf(host to "Marianne", writer to "Leonie")
        val wave = RoomWake(writer, isLast = false, reason = WakeReason.WAVE)
        assertEquals(CommitDecision.Silent, RoomCommit.decide("", false, wave, "Leonie", names, emptyList(), passCall = RoomPass.Call()))
        assertEquals(
            "on his message: the round's anchor",
            CommitDecision.React(null, "👍", "react"),
            RoomCommit.decide("", false, wave, "Leonie", names, emptyList(), passCall = RoomPass.Call("👍")),
        )
        val chime = RoomCommit.judged(RoomWake(writer, isLast = false, reason = WakeReason.CHIME, addressedBy = host))
        assertEquals(
            "on the answer it read",
            CommitDecision.React(leadAnswer, "😂", "react"),
            RoomCommit.decide("", false, chime, "Leonie", names, emptyList(), hopSource = leadAnswer, passCall = RoomPass.Call("😂")),
        )
        val named = RoomWake(writer, isLast = false, reason = WakeReason.MENTIONED)
        assertEquals("named, staying quiet is still her call", CommitDecision.Silent, RoomCommit.decide("", false, named, "Leonie", names, emptyList(), passCall = RoomPass.Call()))
        val whisper = RoomWake(writer, isLast = false, reason = WakeReason.WHISPER)
        assertEquals("a whisper has no message to react on", CommitDecision.Silent, RoomCommit.decide("", false, whisper, "Leonie", names, emptyList(), passCall = RoomPass.Call("👍")))
        val alone = RoomWake(writer, isLast = false, reason = WakeReason.HOST, othersDue = false)
        assertEquals(
            "the host answering alone is asked once more, not left at an emoji",
            CommitDecision.Silent,
            RoomCommit.decide("", false, alone, "Leonie", names, emptyList(), passCall = RoomPass.Call("👍")),
        )
        assertEquals(
            "on its second try its emoji stands",
            CommitDecision.React(null, "👍", "react"),
            RoomCommit.decide("", false, alone.copy(passedAlone = true), "Leonie", names, emptyList(), passCall = RoomPass.Call("👍")),
        )
        assertEquals("other tool work posts", CommitDecision.Post, RoomCommit.decide("", true, wave, "Leonie", names, emptyList(), passCall = RoomPass.Call()))
        assertEquals(
            "words written alongside the call do not post",
            CommitDecision.Silent,
            RoomCommit.decide("Nothing to add from me.", false, chime, "Leonie", names, emptyList(), passCall = RoomPass.Call()),
        )
    }

    @Test
    fun `a member turn that only called room_pass used no tools, carries the call and showed nothing`() {
        val wake = RoomWake(writer, isLast = false, reason = WakeReason.WAVE)
        val quiet = RoomMemberTurn(writer, wake, RoomMemberTurn.Kind.WAVE, anchorId = null, write = {})
        quiet.apply(listOf(passing("""{"react":"🎉"}""")))
        assertFalse(quiet.usedTools())
        assertEquals(RoomPass.Call("🎉"), quiet.passCall())
        assertTrue("nothing went on screen", quiet.shownIds().isEmpty())

        val worked = RoomMemberTurn(writer, wake, RoomMemberTurn.Kind.WAVE, anchorId = null, write = {})
        worked.apply(listOf(passing(before = toolReply().parts)))
        assertTrue(worked.usedTools())
    }

    @Test
    fun `staying quiet never shows, and the hold hides only a whole pass or react word`() {
        assertFalse(RoomVisibility.visibleWhileStreaming(passing()))
        assertEquals("a room_pass call reads as thinking, never as a tool", MemberState.THINKING to null, RoomVisibility.phaseOf(listOf(passing())))
        assertTrue("any other tool shows at once", RoomVisibility.visibleWhileStreaming(toolReply()))
        assertEquals(MemberState.WRITING, RoomVisibility.phaseOf(listOf(said("Passport is ready, see above."))).first)
        assertTrue(RoomVisibility.visibleWhileStreaming(said("Passport is ready, see above.")))
        assertTrue("SKIP is no longer held back", RoomVisibility.visibleWhileStreaming(said("Skip the museum, the queue is long.")))
        assertTrue(RoomVisibility.visibleWhileStreaming(said("Reaction time matters here.")))
        assertFalse(RoomVisibility.visibleWhileStreaming(said("PASS: the museum is closed on Mondays")))
        assertFalse(RoomVisibility.visibleWhileStreaming(said("REACT 👍 that is the one")))
        // A host that thought, then stayed quiet, keeps a thinking card with no card for the call.
        val card = RoomVisibility.thinkingOnly(passing(before = listOf(UIMessagePart.Reasoning(reasoning = "nothing to add here"))))!!
        assertTrue(card.parts.toString(), card.parts.single() is UIMessagePart.Reasoning)
    }

    @Test
    fun `a pass or an emoji being written never reads as writing`() {
        fun saying(text: String) = listOf(said(text))
        assertEquals(MemberState.THINKING, RoomVisibility.phaseOf(saying("PASS")).first)
        assertEquals(MemberState.THINKING, RoomVisibility.phaseOf(saying("PASS: the museum is closed on Mondays")).first)
        assertEquals(MemberState.THINKING, RoomVisibility.phaseOf(saying("REACT 👍")).first)
        assertEquals(MemberState.THINKING, RoomVisibility.phaseOf(saying("👍")).first)
        assertEquals(MemberState.WRITING, RoomVisibility.phaseOf(saying("It books out by May, so book this week.")).first)
        // A sub-agent's own card holds nothing back: any words are writing.
        assertEquals(MemberState.WRITING, RoomVisibility.phaseOf(saying("Skipping the cache."), mayPass = false).first)
        assertEquals(MemberState.WRITING, RoomVisibility.phaseOf(saying("Done."), mayPass = false).first)
        assertEquals(MemberState.THINKING, RoomVisibility.phaseOf(saying("   "), mayPass = false).first)
    }

    @Test
    fun `a failure marker is not silence and not speech`() {
        val failed = RoomPass.failureMarker(writer)
        assertTrue(RoomPass.isFailure(failed))
        assertFalse(RoomPass.isMarker(failed))
        assertTrue(RoomPass.isDropped(failed))
    }
}
