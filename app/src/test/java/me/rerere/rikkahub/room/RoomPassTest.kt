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
 * Silence in a room.
 *
 * A member is offered `PASS` only when silence is a fair answer (the floor was open, a colleague
 * asked, board work was continued). A member the owner addressed is never offered it, so its
 * "Pass." to a real question stays an answer: the bug the old `<silent/>` token was invented for.
 * `PASS: <one line>` is a raised hand, a different take the owner can let in later.
 */
class RoomPassTest {

    private val writer = Uuid.parse("cccccccc-0000-0000-0000-000000000003")

    private fun reply(text: String) = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = if (text.isEmpty()) emptyList() else listOf(UIMessagePart.Text(text)),
        speakerId = writer,
    )

    private fun toolReply() = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(UIMessagePart.Tool(toolCallId = "c1", toolName = "web_search", input = "{}")),
        speakerId = writer,
    )

    @Test
    fun `an addressed member's Pass is an answer`() {
        assertEquals(RoomPass.Verdict.Speech, RoomPass.classify("Pass.", passOffered = false))
        assertEquals(RoomPass.Verdict.Speech, RoomPass.classify("Pass", passOffered = false))
        assertEquals(RoomPass.Verdict.Speech, RoomPass.classify("PASS: the museum is closed", passOffered = false))
        assertFalse(RoomPass.isPass(listOf(reply("Skip it."))))
    }

    @Test
    fun `a bare uppercase PASS is silence even where it was not offered`() {
        assertEquals(RoomPass.Verdict.Silent, RoomPass.classify("PASS", passOffered = false))
        assertEquals(RoomPass.Verdict.Silent, RoomPass.classify("**PASS**", passOffered = false))
        assertEquals(RoomPass.Verdict.Silent, RoomPass.classify("PASS.", passOffered = false))
    }

    @Test
    fun `a host offered PASS because others are due is judged as offered`() {
        val host = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001")
        val names = mapOf(host to "Marianne", writer to "Leonie")
        val offered = RoomWake(host, isLast = false, reason = WakeReason.HOST, othersDue = true)
        assertTrue(offered.passOffered)
        assertFalse("answering alone", offered.copy(othersDue = false).passOffered)
        assertFalse("its second try", offered.copy(passedAlone = true).passOffered)
        assertEquals(CommitDecision.Silent, RoomCommit.decide("PASS.", false, offered, "Marianne", names, emptyList()))
        assertFalse(RoomCommit.speaks("PASS.", false, offered, "Marianne", names))
        val note = "PASS: Leonie knows this better"
        assertTrue(RoomCommit.decide(note, false, offered, "Marianne", names, emptyList()) is CommitDecision.RaiseHand)
        assertFalse(RoomCommit.speaks(note, false, offered, "Marianne", names))
        assertTrue(RoomPass.isPass(listOf(reply("PASS.")), passOffered = offered.passOffered))
    }

    @Test
    fun `where PASS is offered, decorated forms are silence`() {
        listOf("PASS", "Pass.", "**Pass.**", "`PASS`", "pass!", "[PASS]", "> PASS", "- PASS", "skip").forEach {
            assertEquals(it, RoomPass.Verdict.Silent, RoomPass.classify(it, passOffered = true))
        }
    }

    @Test
    fun `PASS with one short line is a raised hand`() {
        assertEquals(
            RoomPass.Verdict.RaisedHand("museum is closed Mondays"),
            RoomPass.classify("PASS: museum is closed Mondays", passOffered = true),
        )
        assertEquals(
            RoomPass.Verdict.RaisedHand("I'd drive instead"),
            RoomPass.classify("PASS — I'd drive instead", passOffered = true),
        )
        assertEquals(
            RoomPass.Verdict.RaisedHand("worth checking the ferry"),
            RoomPass.classify("PASS\nworth checking the ferry", passOffered = true),
        )
    }

    @Test
    fun `a long text after PASS is an answer`() {
        val long = "PASS: " + "word ".repeat(80)
        assertEquals(RoomPass.Verdict.Speech, RoomPass.classify(long, passOffered = true))
    }

    @Test
    fun `the speaker's own leaked label does not hide a pass`() {
        assertEquals(RoomPass.Verdict.Silent, RoomPass.classify("Rex: PASS", selfName = "Rex", passOffered = true))
        assertEquals(RoomPass.Verdict.Silent, RoomPass.classify("[Rex] PASS", selfName = "Rex", passOffered = true))
    }

    @Test
    fun `a gist never hands off and stays one short line`() {
        assertEquals("ask Juno first", RoomPass.gist("ask @Juno first"))
        val gist = RoomPass.gist("a ".repeat(200))
        assertTrue(gist.length <= 141)
    }

    @Test
    fun `the old silent token still counts`() {
        assertEquals(RoomPass.Verdict.Silent, RoomPass.classify("<silent/>", passOffered = false))
        assertEquals(RoomPass.Verdict.Silent, RoomPass.classify("**<silent/>**", passOffered = true))
        assertTrue(RoomPass.isSentinelText(" <silent/> "))
    }

    @Test
    fun `prose is never silence`() {
        assertEquals(RoomPass.Verdict.Speech, RoomPass.classify("I would pass on that hotel.", passOffered = true))
        assertEquals(RoomPass.Verdict.Speech, RoomPass.classify("Passport is ready.", passOffered = true))
    }

    @Test
    fun `a turn that ran a tool is never a pass`() {
        assertFalse(RoomPass.isPass(listOf(toolReply()), passOffered = true))
    }

    @Test
    fun `nothing produced is a pass and a marker is not speech`() {
        assertTrue(RoomPass.isPass(emptyList()))
        assertTrue(RoomPass.isPass(listOf(RoomPass.marker(writer))))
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
    fun `the rules ask for the word the parser reads`() {
        val rules = RoomPreamble.build(
            self = writer,
            roster = listOf(RoomMemberCard(writer, "Writer"), RoomMemberCard(Uuid.random(), "Host", isLead = true)),
            ownerName = "Sam",
            mode = RoomMode.MENTION,
        )
        assertTrue(rules.contains("answer only: ${RoomPreamble.PASS_WORD}"))
        assertEquals(RoomPass.Verdict.Silent, RoomPass.classify(RoomPreamble.PASS_WORD, passOffered = true))
    }

    @Test
    fun `a failure marker is not silence and not speech`() {
        val failed = RoomPass.failureMarker(writer)
        assertTrue(RoomPass.isFailure(failed))
        assertFalse(RoomPass.isMarker(failed))
        assertTrue(RoomPass.isDropped(failed))
    }
}
