package me.rerere.rikkahub.room

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.RoomPromptContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/** Whispers, nudges and split decisions: the rules under the R5 room extras. */
class RoomExtrasTest {

    private val marianne = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001")
    private val rex = Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002")
    private val juno = Uuid.parse("cccccccc-0000-0000-0000-000000000003")
    private val roster = listOf(marianne, rex, juno)
    private val names = mapOf(marianne to "Marianne", rex to "Rex", juno to "Juno")

    private fun text(message: UIMessage) = message.parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }

    // ---- whispers ----

    @Test
    fun `a whisper and its answer reach only the member it was for`() {
        val whisper = UIMessage(
            role = MessageRole.USER,
            parts = listOf(UIMessagePart.Text("@Rex what do you think of Marianne's plan? SECRET-Q")),
            annotations = listOf(UIMessageAnnotation.RoomTurn(reason = RoomProjection.WHISPER_REASON, addressedBy = rex.toString())),
        )
        val answer = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("Honestly, too expensive. SECRET-A")),
            speakerId = rex,
            annotations = listOf(UIMessageAnnotation.RoomTurn(reason = WakeReason.WHISPER.wire)),
        )
        val history = listOf(UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("hi all"))), whisper, answer)
        val forJuno = RoomProjection.project(history, juno, marianne, names, "Sam")
        assertFalse(forJuno.any { "SECRET" in text(it) })
        val forRex = RoomProjection.project(history, rex, marianne, names, "Sam")
        assertTrue(forRex.any { "SECRET-Q" in text(it) })
        assertTrue(forRex.any { "SECRET-A" in text(it) })
        assertEquals(rex, RoomProjection.whisperFor(whisper, marianne))
        assertEquals(rex, RoomProjection.whisperFor(answer, marianne))
    }

    @Test
    fun `a whisper wakes only its member, privately`() {
        val plan = RoomInTurn.plan(
            WaveInput(text = "thanks", members = roster, hostId = marianne, names = names, ownerName = "Sam", whisperTo = rex)
        )
        assertEquals(RoomTurnPlan.Turns(listOf(RoomWake(rex, isLast = false, reason = WakeReason.WHISPER))), plan)
        assertFalse(WakeReason.WHISPER.offersPass)
    }

    @Test
    fun `a whisper to a member who left is answered by nobody, not turned public`() {
        // R3.5: it used to fall through to an ordinary wave, so every member read it.
        val departed = Uuid.parse("dddddddd-0000-0000-0000-000000000004")
        val plan = RoomInTurn.plan(
            WaveInput(text = "SECRET", members = roster, hostId = marianne, names = names, ownerName = "Sam", whisperTo = departed)
        )
        assertEquals(RoomTurnPlan.Ack(emptyList()), plan)
    }

    @Test
    fun `a whisper is kept out of the search index`() {
        val whisper = UIMessage(
            role = MessageRole.USER,
            parts = listOf(UIMessagePart.Text("@Rex SECRET-Q")),
            annotations = listOf(UIMessageAnnotation.RoomTurn(reason = RoomProjection.WHISPER_REASON, addressedBy = rex.toString())),
        )
        val open = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("hi all")))
        val conversation = me.rerere.rikkahub.data.model.Conversation.ofId(
            Uuid.random(),
            messages = listOf(open, whisper).map { me.rerere.rikkahub.data.model.MessageNode.of(it) },
        )
        val rows = me.rerere.rikkahub.data.db.fts.ftsRowsOf(conversation)
        assertTrue(rows.containsKey(open.id.toString()))
        assertFalse(rows.values.any { "SECRET" in it.text })
    }

    @Test
    fun `a worker's result goes back to the member that dispatched it`() {
        // R3.7: the host used to take every result.
        fun result(requester: String?) = UIMessage(
            role = MessageRole.USER,
            parts = listOf(UIMessagePart.SubAgentResult(runId = "r1", label = "prices", status = "COMPLETED", requester = requester)),
        )
        assertEquals(rex, me.rerere.rikkahub.service.chat.roomResultRequester(result(rex.toString()), roster))
        // Someone no longer in the room, or an older result without one: the host takes it.
        assertEquals(null, me.rerere.rikkahub.service.chat.roomResultRequester(result(Uuid.random().toString()), roster))
        assertEquals(null, me.rerere.rikkahub.service.chat.roomResultRequester(result(null), roster))
    }

    // ---- nudges ----

    @Test
    fun `nudges ride the cue, every step, and nothing else changes`() {
        var notes = emptyList<String>()
        val context = RoomPromptContext(preamble = "## Room", cue = "## Your turn\nAnswer.", nudges = { notes })
        assertEquals(context, context.withNudges())
        notes = listOf("check Saturday too")
        val nudged = context.withNudges()
        assertTrue(nudged.cue!!.startsWith("## Your turn\nAnswer."))
        assertTrue(nudged.cue!!.contains("- check Saturday too"))
        assertEquals(context.preamble, nudged.preamble)
    }

    // ---- split decisions ----

    @Test
    fun `a choice question is worth a split check, chatter is not`() {
        listOf("Gabala or Sheki?", "Which hotel should we book?", "Bakı yoxsa Gəncə?", "Что лучше: поезд или самолёт?").forEach {
            assertTrue(it, RoomSplit.looksLikeChoice(it))
        }
        listOf("thanks!", "Plan the weekend.", "what time is it?").forEach { assertFalse(it, RoomSplit.looksLikeChoice(it)) }
    }

    @Test
    fun `the judge's answer becomes positions only for a real split`() {
        val m1 = Uuid.random()
        val m2 = Uuid.random()
        val byName = mapOf("Rex" to (rex to m1), "Juno" to (juno to m2))
        val split = RoomSplit.parse(
            "```json\n{\"split\": true, \"positions\": [{\"by\": \"Rex\", \"gist\": \"Gabala, for the lake\"}, {\"by\": \"juno\", \"gist\": \"Sheki, cheaper\"}]}\n```",
            byName,
        )
        assertEquals(listOf(rex, juno), split.map { it.member })
        assertEquals(m2, split[1].messageId)
        assertTrue(RoomSplit.parse("{\"split\": false, \"positions\": []}", byName).isEmpty())
        assertTrue(RoomSplit.parse("no idea", byName).isEmpty())
        assertTrue(RoomSplit.parse("{\"split\": true, \"positions\": [{\"by\": \"Rex\", \"gist\": \"x\"}]}", byName).isEmpty())
        assertTrue(RoomSplit.parse("{\"split\": true, \"positions\": [{\"by\": \"Bob\", \"gist\": \"x\"}, {\"by\": \"Rex\", \"gist\": \"y\"}]}", byName).isEmpty())
    }
}
