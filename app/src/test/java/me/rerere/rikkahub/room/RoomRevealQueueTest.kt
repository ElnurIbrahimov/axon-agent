package me.rerere.rikkahub.room

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.data.model.updateRoomMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import kotlin.uuid.Uuid

/**
 * Members work at once but appear one at a time: one reply streams, the rest are held and shown
 * whole in turn, each compared with what is already on screen first.
 */
class RoomRevealQueueTest {

    private val marianne = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001")
    private val rex = Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002")
    private val juno = Uuid.parse("cccccccc-0000-0000-0000-000000000003")
    private val names = mapOf(marianne to "Marianne", rex to "Rex", juno to "Juno")

    // ---- the queue ----

    @Test
    fun `in a blind wave the first to speak streams, the others wait for their turn`() = runBlocking {
        val queue = RoomRevealQueue()
        queue.join(rex, RoomRevealQueue.Stream.FIRST_ONLY)
        queue.join(juno, RoomRevealQueue.Stream.FIRST_ONLY)
        assertTrue(queue.mayStream(rex))
        assertFalse("one reply on screen at a time", queue.mayStream(juno))
        assertEquals(listOf(juno), queue.upNext())

        queue.awaitTurn(rex)
        queue.done(rex, shown = true)
        assertFalse("after a reply is shown, the rest are shown whole", queue.mayStream(juno))
        withTimeout(1_000) { queue.awaitTurn(juno) }
        queue.done(juno, shown = true)
        assertTrue(queue.upNext().isEmpty())
    }

    @Test
    fun `a chime-in never streams, and finished replies show in the order they finished`() = runBlocking {
        val queue = RoomRevealQueue()
        queue.join(marianne, RoomRevealQueue.Stream.LIVE)
        listOf(rex, juno).forEach { queue.join(it, RoomRevealQueue.Stream.HELD) }
        assertTrue(queue.mayStream(marianne))
        assertFalse(queue.mayStream(rex))
        assertEquals(listOf(rex, juno), queue.upNext())

        val order = Collections.synchronizedList(mutableListOf<Uuid>())
        val juno1 = async(Dispatchers.Default) { queue.awaitTurn(juno); order += juno; queue.done(juno, true) }
        withTimeout(1_000) { while (queue.upNext().firstOrNull() != juno) delay(5) }
        val rex1 = async(Dispatchers.Default) { queue.awaitTurn(rex); order += rex; queue.done(rex, true) }
        withTimeout(1_000) { while (queue.upNext() != listOf(juno, rex)) delay(5) }
        assertTrue("nobody settles while the lead is on screen", order.isEmpty())

        queue.done(marianne, shown = true)
        withTimeout(1_000) { juno1.await(); rex1.await() }
        assertEquals(listOf(juno, rex), order.toList())
    }

    @Test
    fun `a pass shown nothing, so the next member may still stream`() {
        val queue = RoomRevealQueue()
        queue.join(rex, RoomRevealQueue.Stream.FIRST_ONLY)
        queue.join(juno, RoomRevealQueue.Stream.FIRST_ONLY)
        assertTrue(queue.mayStream(rex))
        queue.done(rex, shown = false)
        assertTrue(queue.mayStream(juno))
    }

    @Test
    fun `two replies finishing at the same moment are compared with each other (B2)`() = runBlocking {
        // The settle step used to snapshot the replies shown so far, then add its own later:
        // two members finishing together both saw nothing and both posted the same point.
        repeat(20) {
            val queue = RoomRevealQueue()
            val committed = Collections.synchronizedList(mutableListOf<CommittedReply>())
            val go = CompletableDeferred<Unit>()
            suspend fun finish(member: Uuid, text: String): CommitDecision {
                queue.join(member, RoomRevealQueue.Stream.FIRST_ONLY)
                go.await()
                queue.awaitTurn(member)
                try {
                    val shown = committed.toList()
                    delay(10) // the old race window: what is shown was read, this reply not yet added
                    val decision = RoomCommit.decide(text, false, RoomWake(member, false, WakeReason.WAVE), names.getValue(member), names, shown)
                    if (decision == CommitDecision.Post) committed += CommittedReply(member, Uuid.random(), text)
                    return decision
                } finally {
                    queue.done(member, shown = true)
                }
            }
            val a = async(Dispatchers.Default) { finish(rex, "Qafqaz Riviera is the best pick, right on the lake.") }
            val b = async(Dispatchers.Default) { finish(juno, "Qafqaz Riviera is the best pick, it is right on the lake.") }
            go.complete(Unit)
            val decisions = withTimeout(5_000) { listOf(a.await(), b.await()) }
            assertEquals(decisions.toString(), 1, decisions.count { it == CommitDecision.Post })
            assertEquals(decisions.toString(), 1, decisions.count { it is CommitDecision.Duplicate })
        }
    }

    // ---- a held reply ----

    private val owner = UIMessage.user("Where should we stay in Gabala?")

    private fun reply(member: Uuid, text: String, id: Uuid) =
        UIMessage(id = id, role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text(text)), speakerId = member)

    @Test
    fun `a held reply writes nothing while it streams and appears whole at its turn`() {
        val state = MutableStateFlow(Conversation(assistantId = marianne, messageNodes = listOf(owner.toMessageNode())))
        val turn = RoomMemberTurn(
            member = rex,
            wake = RoomWake(rex, false, WakeReason.CHIME, addressedBy = marianne),
            kind = RoomMemberTurn.Kind.HOP,
            anchorId = owner.id,
            write = { transform -> state.update(transform) },
            mayShow = { false },
        )
        val id = Uuid.random()
        turn.shapeInput(state.value.currentMessages)
        turn.apply(state.value.currentMessages + reply(rex, "Gabala Garden is quieter, and cheaper too.", id))
        assertEquals(1, state.value.messageNodes.size)
        assertTrue(turn.shownIds().isEmpty())

        turn.reveal()
        assertEquals(listOf(owner.id, id), state.value.currentMessages.map { it.id })
        assertTrue(id in turn.shownIds())
    }

    @Test
    fun `a repeat arrives already folded, in the same write as the agrees reaction`() {
        val lead = reply(marianne, "Qafqaz Riviera, on the lake.", Uuid.random())
        val state = MutableStateFlow(Conversation(assistantId = marianne, messageNodes = listOf(owner.toMessageNode(), lead.toMessageNode())))
        val seen = Collections.synchronizedList(mutableListOf<Conversation>())
        val turn = RoomMemberTurn(
            member = rex,
            wake = RoomWake(rex, false, WakeReason.CHIME, addressedBy = marianne),
            kind = RoomMemberTurn.Kind.HOP,
            anchorId = owner.id,
            write = { transform -> state.update(transform); seen += state.value },
            mayShow = { false },
        )
        val id = Uuid.random()
        turn.shapeInput(state.value.currentMessages)
        turn.apply(state.value.currentMessages + reply(rex, "Qafqaz Riviera, it is on the lake.", id))
        val mark = UIMessageAnnotation.RoomTurn(reason = "duplicate", target = lead.id.toString())
        turn.reveal(
            edit = { it.copy(annotations = it.annotations + mark) },
            then = { current ->
                current.updateRoomMessage(lead.id) {
                    it.copy(annotations = it.annotations.plus(UIMessageAnnotation.RoomTurn(reason = "agreed-by-rex")))
                }
            },
        )
        assertEquals("one write", 1, seen.size)
        val written = seen.single().currentMessages
        assertTrue("never on screen unfolded", written.first { it.id == id }.annotations.contains(mark))
        assertNotNull(written.first { it.id == lead.id }.annotations.firstOrNull { it is UIMessageAnnotation.RoomTurn })
    }

    @Test
    fun `a held reply's open reasoning is closed when it is shown`() {
        val state = MutableStateFlow(Conversation(assistantId = marianne, messageNodes = listOf(owner.toMessageNode())))
        val turn = RoomMemberTurn(
            member = rex,
            wake = RoomWake(rex, false, WakeReason.CHIME),
            kind = RoomMemberTurn.Kind.HOP,
            anchorId = owner.id,
            write = { transform -> state.update(transform) },
            mayShow = { false },
        )
        val id = Uuid.random()
        turn.shapeInput(state.value.currentMessages)
        turn.apply(
            state.value.currentMessages + UIMessage(
                id = id,
                role = MessageRole.ASSISTANT,
                parts = listOf(UIMessagePart.Reasoning(reasoning = "hmm", finishedAt = null), UIMessagePart.Text("Gabala Garden is quieter.")),
                speakerId = rex,
            )
        )
        turn.reveal()
        val reasoning = state.value.currentMessages.first { it.id == id }.parts.filterIsInstance<UIMessagePart.Reasoning>().single()
        assertNotNull(reasoning.finishedAt)
    }

    // ---- the meaning-level repeat check ----

    @Test
    fun `a paraphrase with the same meaning is a repeat, a different place, number or negation is not`() {
        val earlier = "Gabala is the best pick, it is close and cool in summer."
        assertTrue(RoomSimilarity.isSemanticRepeat("Gabala is the pick: close by and cool in summer.", earlier, cosine = 0.95))
        assertFalse("below the line", RoomSimilarity.isSemanticRepeat("Gabala is the pick: close by and cool in summer.", earlier, cosine = 0.80))
        assertFalse("another place", RoomSimilarity.isSemanticRepeat("Sheki is the best pick, it is close and cool in summer.", earlier, cosine = 0.97))
        assertFalse("another number", RoomSimilarity.isSemanticRepeat("Gabala is best, 2 hours away.", "Gabala is best, 3 hours away.", cosine = 0.98))
        assertFalse("a negation", RoomSimilarity.isSemanticRepeat("Gabala is not the best pick.", "Gabala is the best pick.", cosine = 0.97))
        assertFalse(
            "much longer: it adds something",
            RoomSimilarity.isSemanticRepeat(
                "Gabala is the pick, close and cool, and the cable car up Tufandag is open all summer so take the kids up early before the queue.",
                "Gabala is the pick, close and cool.",
                cosine = 0.93,
            ),
        )
        assertTrue(
            "member names do not count as new",
            RoomSimilarity.isSemanticRepeat("close and cool, as Marianne said.", "close and cool in summer", 0.95, listOf("Marianne")),
        )
    }

    @Test
    fun `cosine of vectors`() {
        assertEquals(1.0, RoomSimilarity.cosine(floatArrayOf(1f, 2f), floatArrayOf(2f, 4f)), 1e-6)
        assertEquals(0.0, RoomSimilarity.cosine(floatArrayOf(1f, 0f), floatArrayOf(0f, 1f)), 1e-6)
        assertEquals("different models' vectors are not compared", 0.0, RoomSimilarity.cosine(floatArrayOf(1f), floatArrayOf(1f, 0f)), 1e-6)
    }
}
