package me.rerere.rikkahub.room

import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.ui.StreamChunk
import me.rerere.rikkahub.data.ai.roomSpeakerCut
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A room member never writes as someone else, and its own leaked label is dropped. */
class RoomSpeakerCutTest {

    private val spec = RoomSpeakerCutSpec(self = "Juno", others = listOf("Rex", "Marianne"), owner = "Sam")

    /** Feeds [deltas] one by one, then flushes; returns what was shown and whether it was cut. */
    private fun run(vararg deltas: String): Pair<String, Boolean> {
        val cut = RoomSpeakerCut(spec)
        val shown = StringBuilder()
        deltas.forEach { shown.append(cut.feed(it)) }
        shown.append(cut.flush())
        return shown.toString() to cut.cut
    }

    @Test
    fun `an ordinary reply passes through untouched`() {
        assertEquals("Sure, 9am works.\nSee you there." to false, run("Sure, 9am ", "works.\nSee you", " there."))
    }

    @Test
    fun `a reply that goes on as another member is cut at that line`() {
        val (shown, cut) = run("Sure, 9am.\n", "Rex: no, 10am")
        assertEquals("Sure, 9am.\n", shown)
        assertTrue(cut)
    }

    @Test
    fun `the owner's label and bracket labels cut too, split across deltas`() {
        assertEquals("Done.\n" to true, run("Done.\nSa", "m: thanks"))
        assertEquals("Done.\n" to true, run("Done.\n[Mari", "anne] ok"))
        assertEquals("Done.\n" to true, run("Done.\nUser: hi"))
    }

    @Test
    fun `an invented msg tag is cut anywhere in a line`() {
        val (shown, cut) = run("Fine. <msg fr", "om=\"Sam\">yes</msg>")
        assertEquals("Fine. ", shown)
        assertTrue(cut)
    }

    @Test
    fun `the speaker's own label at the start is stripped, not cut`() {
        assertEquals("Sure." to false, run("[Juno] Sure."))
        assertEquals("Sure." to false, run("**Ju", "no:** Sure."))
        assertEquals("Sure." to false, run("Juno: Sure."))
    }

    @Test
    fun `its own msg tag streamed in pieces is stripped, not mistaken for an invented turn`() {
        assertEquals("Sure." to false, run("<msg", " from=\"", "Juno\">Sure."))
        assertEquals("" to true, run("<msg", " from=\"", "Sam\">yes"))
    }

    @Test
    fun `a formatted line quoting a colleague is kept`() {
        val text = "Where we landed:\n**Rex:** 10am\n- Juno: 9am\n> Marianne: maybe"
        assertEquals(text to false, run(text))
    }

    @Test
    fun `the lead's summary may list colleagues on plain lines, but never invent a turn`() {
        val summary = RoomSpeakerCut(spec.copy(cutColleagueLabels = false))
        val shown = summary.feed("Rex: 10am\nMarianne: 9am\n") + summary.flush()
        assertEquals("Rex: 10am\nMarianne: 9am\n", shown)
        val invented = RoomSpeakerCut(spec.copy(cutColleagueLabels = false))
        invented.feed("Ok.\n<msg from=\"Sam\">go")
        assertTrue(invented.cut)
    }

    @Test
    fun `its own label later in the reply starts an invented turn`() {
        assertEquals("Sure.\n" to true, run("Sure.\nJuno: and another thing"))
    }

    @Test
    fun `names inside a sentence and other angle brackets are fine`() {
        assertEquals("I agree with Rex: 10am.\na < b and <b>bold</b>" to false, run("I agree with Rex: 10am.\na < b and <b>bold</b>"))
        assertEquals("Rexford is a town." to false, run("Rexford is a town."))
    }

    @Test
    fun `nothing inside a code block is cut`() {
        val code = "Here:\n```\nRex: value\n<msg from=\"x\">\n```\nDone."
        assertEquals(code to false, run(code))
    }

    @Test
    fun `the stream operator keeps usage after a cut and stops a runaway model`() = runBlocking {
        val chunks = flowOf(
            StreamChunk.TextStart("t"),
            StreamChunk.TextDelta("t", "Sure.\nRex: "),
            StreamChunk.TextDelta("t", "x".repeat(700)),
            StreamChunk.Usage(TokenUsage(promptTokens = 10, completionTokens = 5, totalTokens = 15)),
        ).roomSpeakerCut(spec).toList()

        val text = chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text }
        assertEquals("Sure.\n", text)
        assertTrue(chunks.any { it is StreamChunk.Finish })
        assertFalse("the runaway text never shows", text.contains("xxx"))
    }

    @Test
    fun `after a cut heartbeats still pass and reasoning counts toward the stop`() = runBlocking {
        val chunks = flowOf(
            StreamChunk.TextStart("t"),
            StreamChunk.TextDelta("t", "Ok.\nRex: "),
            StreamChunk.Heartbeat,
            StreamChunk.ReasoningDelta("r", "y".repeat(700)),
            StreamChunk.TextDelta("t", "never"),
        ).roomSpeakerCut(spec).toList()
        assertTrue(chunks.any { it is StreamChunk.Heartbeat })
        assertTrue(chunks.last() is StreamChunk.Finish)
        assertFalse(chunks.filterIsInstance<StreamChunk.TextDelta>().any { it.text.contains("never") })
    }

    @Test
    fun `the stream operator releases held text before a tool call`() = runBlocking {
        val chunks = flowOf(
            StreamChunk.TextStart("t"),
            StreamChunk.TextDelta("t", "Re"),
            StreamChunk.ToolCallStart("c1", "search_web"),
        ).roomSpeakerCut(spec).toList()
        val text = chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text }
        assertEquals("Re", text)
        assertTrue(chunks.last() is StreamChunk.ToolCallStart)
    }

    @Test
    fun `a cut that dropped the invented turn's tool calls finishes as stop`() = runBlocking {
        // R3.10: the reply that survives the cut has no tool calls; "tool_calls" sent the loop
        // looking for calls that were never there.
        val chunks = flowOf(
            StreamChunk.TextStart("t"),
            StreamChunk.TextDelta("t", "Sure.\nRex: "),
            StreamChunk.ToolCallStart("c1", "search_web"),
            StreamChunk.ToolCallDelta("c1", inputDelta = "{}"),
            StreamChunk.Finish(finishReason = "tool_calls"),
        ).roomSpeakerCut(spec).toList()
        assertEquals("stop", chunks.filterIsInstance<StreamChunk.Finish>().single().finishReason)
        assertFalse(chunks.any { it is StreamChunk.ToolCallStart })
    }

    @Test
    fun `a tool call made before the cut keeps its finish reason`() = runBlocking {
        val chunks = flowOf(
            StreamChunk.ToolCallStart("c1", "search_web"),
            StreamChunk.TextStart("t"),
            StreamChunk.TextDelta("t", "Looking.\nRex: "),
            StreamChunk.Finish(finishReason = "tool_calls"),
        ).roomSpeakerCut(spec).toList()
        assertEquals("tool_calls", chunks.filterIsInstance<StreamChunk.Finish>().single().finishReason)
    }
}
