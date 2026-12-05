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
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.ui.components.room.RingPresence
import me.rerere.rikkahub.ui.components.room.ringPresenceOf
import me.rerere.rikkahub.ui.components.subagent.SculptureMotion
import me.rerere.rikkahub.ui.components.subagent.sculptureMotion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import kotlin.uuid.Uuid

/**
 * A3, replies arrive alive: a held reply types in when it gets the floor instead of popping in
 * whole; the host's thinking shows as it comes, as in a 1:1 chat; the next ready member's face
 * shows a lit rim. With reduced motion a reply appears whole.
 */
class RoomRepliesAliveTest {

    private val marianne = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001")
    private val rex = Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002")
    private val juno = Uuid.parse("cccccccc-0000-0000-0000-000000000003")

    // ---- how long a reply types in ----

    @Test
    fun `a held reply types in over 0_6 to 1_2 s, longer for a longer reply`() {
        assertEquals(600L, RoomRevealQueue.typeInMs("Gabala Garden is quieter.".length))
        assertEquals(1_200L, RoomRevealQueue.typeInMs(800))
        assertEquals("never slower than 1.2 s", 1_200L, RoomRevealQueue.typeInMs(6_000))
        val medium = RoomRevealQueue.typeInMs(300)
        assertTrue("a few sentences: $medium", medium in 700L..1_000L)

        var last = 0L
        for (chars in RoomRevealQueue.TYPE_IN_MIN_CHARS..3_000 step 7) {
            val ms = RoomRevealQueue.typeInMs(chars)
            assertTrue("$chars chars: $ms ms", ms in 600L..1_200L)
            assertTrue("$chars chars: never shorter for a longer reply", ms >= last)
            last = ms
        }
    }

    @Test
    fun `a word or two shows whole, and with reduced motion every reply does`() {
        assertEquals(0L, RoomRevealQueue.typeInMs("Yes.".length))
        assertEquals(0L, RoomRevealQueue.typeInMs(0))
        assertEquals(0L, RoomRevealQueue.typeInMs(400, reducedMotion = true))
        assertEquals(0L, RoomRevealQueue.typeInMs(4_000, reducedMotion = true))
    }

    // ---- the order, and who is ready ----

    @Test
    fun `while a reply types in the next waits, and replies keep the order they finished in`() = runBlocking {
        val readies = Collections.synchronizedList(mutableListOf<Uuid?>())
        val queue = RoomRevealQueue(onChange = { _, ready -> readies += ready })
        listOf(marianne, rex, juno).forEach { queue.join(it, RoomRevealQueue.Stream.HELD) }
        val order = Collections.synchronizedList(mutableListOf<Uuid>())

        // Marianne finishes first and gets the floor at once; her reply types in until [typed].
        val typed = CompletableDeferred<Unit>()
        val first = async(Dispatchers.Default) { queue.awaitTurn(marianne); order += marianne; typed.await(); queue.done(marianne, true) }
        withTimeout(1_000) { while (order.isEmpty()) delay(5) }
        assertNull("nobody waits yet", queue.readyNext())

        val second = async(Dispatchers.Default) { queue.awaitTurn(rex); order += rex; queue.done(rex, true) }
        withTimeout(1_000) { while (queue.readyNext() != rex) delay(5) }
        val third = async(Dispatchers.Default) { queue.awaitTurn(juno); order += juno; queue.done(juno, true) }
        withTimeout(1_000) { while (queue.upNext() != listOf(rex, juno)) delay(5) }
        assertEquals("nobody settles while a reply types in", listOf(marianne), order.toList())
        assertEquals("the first finished reply is the next ready one", rex, queue.readyNext())

        typed.complete(Unit)
        withTimeout(1_000) { first.await(); second.await(); third.await() }
        assertEquals(listOf(marianne, rex, juno), order.toList())
        assertNull(queue.readyNext())
        assertTrue("the room heard who was ready", rex in readies)
        assertNull("and that nobody is any more", readies.last())
    }

    @Test
    fun `a member still writing is up next but not ready`() {
        val queue = RoomRevealQueue()
        queue.join(marianne, RoomRevealQueue.Stream.LIVE)
        queue.join(rex, RoomRevealQueue.Stream.HELD)
        assertTrue(queue.mayStream(marianne))
        assertFalse(queue.mayStream(rex))
        assertEquals(listOf(rex), queue.upNext())
        assertNull(queue.readyNext())
    }

    // ---- the lit rim ----

    @Test
    fun `the next ready member's face shows a lit rim while its reply waits, and holds still`() {
        assertEquals(RingPresence.READY, ringPresenceOf(MemberPresence(MemberState.WRITING), ready = true))
        assertEquals(RingPresence.READY, ringPresenceOf(MemberPresence(MemberState.THINKING), ready = true))
        assertEquals(RingPresence.WORKING, ringPresenceOf(MemberPresence(MemberState.WRITING), ready = false))
        assertEquals("shown: done, not ready", RingPresence.DONE, ringPresenceOf(MemberPresence(MemberState.DONE), ready = true))
        assertEquals(RingPresence.IDLE, ringPresenceOf(null, ready = true))
        assertEquals("its words are done: the face rests", SculptureMotion.REST, sculptureMotion(RingPresence.READY))
    }

    // ---- the host's thinking ----

    @Test
    fun `the host's thinking shows as it comes, a member that may pass keeps its hold`() {
        assertTrue(RoomVisibility.showsThinking(RoomRevealQueue.Stream.LIVE, WakeReason.HOST))
        assertTrue("one named member answers him", RoomVisibility.showsThinking(RoomRevealQueue.Stream.LIVE, WakeReason.MENTIONED))
        assertTrue(RoomVisibility.showsThinking(RoomRevealQueue.Stream.LIVE, WakeReason.REPLY))
        assertFalse("a hand-off may pass", RoomVisibility.showsThinking(RoomRevealQueue.Stream.LIVE, WakeReason.ADDRESSED))
        assertFalse("a chime-in is held", RoomVisibility.showsThinking(RoomRevealQueue.Stream.HELD, WakeReason.CHIME))
        assertFalse("a blind wave may pass", RoomVisibility.showsThinking(RoomRevealQueue.Stream.FIRST_ONLY, WakeReason.WAVE))
        assertFalse("team steps are posted as they are", RoomVisibility.showsThinking(null, WakeReason.TASK_WORK))
    }

    private val owner = UIMessage.user("Where should we stay in Gabala?")

    private fun hostTurn(state: MutableStateFlow<Conversation>, mayShow: () -> Boolean = { true }) = RoomMemberTurn(
        member = marianne,
        wake = RoomWake(marianne, false, WakeReason.HOST),
        kind = RoomMemberTurn.Kind.WAVE,
        anchorId = owner.id,
        write = { transform -> state.update(transform) },
        mayShow = mayShow,
        showsThinking = true,
    ).also { it.shapeInput(state.value.currentMessages) }

    private fun thinking(id: Uuid, thought: String, text: String) = UIMessage(
        id = id,
        role = MessageRole.ASSISTANT,
        parts = listOfNotNull(
            UIMessagePart.Reasoning(reasoning = thought, finishedAt = null),
            text.takeIf { it.isNotEmpty() }?.let { UIMessagePart.Text(it) },
        ),
        speakerId = marianne,
    )

    private fun written(state: MutableStateFlow<Conversation>, id: Uuid) = state.value.currentMessages.firstOrNull { it.id == id }

    private fun UIMessage.text() = parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }

    @Test
    fun `a thinking host is on screen with its thinking, its first words held back`() {
        val state = MutableStateFlow(Conversation(assistantId = marianne, messageNodes = listOf(owner.toMessageNode())))
        val turn = hostTurn(state)
        val id = Uuid.random()

        turn.apply(state.value.currentMessages + thinking(id, "Gabala or Sheki? Gabala is closer.", ""))
        val shown = written(state, id)!!
        assertTrue("the thinking is on screen", shown.parts.any { it is UIMessagePart.Reasoning })
        assertEquals(setOf(id), turn.shownIds())
        assertFalse("no words on screen yet: a correction still drops it", turn.wordsShown())

        turn.apply(state.value.currentMessages + thinking(id, "Gabala or Sheki? Gabala is closer.", "PASS"))
        assertEquals("a pass never flashes", "", written(state, id)!!.text())

        turn.apply(state.value.currentMessages + thinking(id, "Gabala or Sheki? Gabala is closer.", "Gabala Garden: quieter, and cheaper."))
        assertEquals("Gabala Garden: quieter, and cheaper.", written(state, id)!!.text())
        assertTrue(turn.wordsShown())
    }

    @Test
    fun `a host's short answer under the hold is written whole at its turn`() {
        val state = MutableStateFlow(Conversation(assistantId = marianne, messageNodes = listOf(owner.toMessageNode())))
        val turn = hostTurn(state)
        val id = Uuid.random()
        turn.apply(state.value.currentMessages + thinking(id, "Short one.", "Gabala."))
        assertEquals("", written(state, id)!!.text())

        turn.reveal()
        assertEquals("Gabala.", written(state, id)!!.text())
        assertTrue(turn.wordsShown())
    }

    @Test
    fun `a thinking host that passes keeps its thinking as a finished card, without the pass`() {
        val state = MutableStateFlow(Conversation(assistantId = marianne, messageNodes = listOf(owner.toMessageNode())))
        val turn = hostTurn(state)
        val id = Uuid.random()
        turn.apply(state.value.currentMessages + thinking(id, "Nothing to add.", "PASS"))

        // What the room does with a pass or a reaction (ChatRoomParallel.hide).
        state.update { turn.withdraw(it) }
        val card = written(state, id)!!
        assertEquals("Nothing to add.", card.parts.filterIsInstance<UIMessagePart.Reasoning>().single().reasoning)
        assertNotNull("finished", card.parts.filterIsInstance<UIMessagePart.Reasoning>().single().finishedAt)
        assertEquals("the pass never shows", "", card.text())
    }

    @Test
    fun `a member that may pass withdraws whole, words and all`() {
        val state = MutableStateFlow(Conversation(assistantId = marianne, messageNodes = listOf(owner.toMessageNode())))
        val turn = RoomMemberTurn(
            member = rex,
            wake = RoomWake(rex, false, WakeReason.ADDRESSED, addressedBy = marianne),
            kind = RoomMemberTurn.Kind.HOP,
            anchorId = owner.id,
            write = { transform -> state.update(transform) },
        ).also { it.shapeInput(state.value.currentMessages) }
        val id = Uuid.random()
        turn.apply(state.value.currentMessages + thinking(id, "Hmm.", "Agreed, that is the right pick.").copy(speakerId = rex))
        assertTrue(written(state, id) != null)

        state.update { turn.withdraw(it) }
        assertNull(written(state, id))
    }

    // ---- a failed turn ----

    @Test
    fun `a held reply that fails shows the words it wrote, marked failed`() {
        val state = MutableStateFlow(Conversation(assistantId = marianne, messageNodes = listOf(owner.toMessageNode())))
        val turn = RoomMemberTurn(
            member = rex,
            wake = RoomWake(rex, false, WakeReason.CHIME, addressedBy = marianne),
            kind = RoomMemberTurn.Kind.HOP,
            anchorId = owner.id,
            write = { transform -> state.update(transform) },
            mayShow = { false },
        ).also { it.shapeInput(state.value.currentMessages) }
        val id = Uuid.random()
        turn.apply(
            state.value.currentMessages +
                UIMessage(id = id, role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("Gabala Garden is qui")), speakerId = rex)
        )
        assertNull(written(state, id))

        assertTrue(turn.revealFailed())
        val shown = written(state, id)!!
        assertEquals("Gabala Garden is qui", shown.text())
        assertEquals("failed", shown.stopReason)
        assertTrue(turn.wordsShown())
    }

    @Test
    fun `a turn that failed before writing anything shows nothing`() {
        val state = MutableStateFlow(Conversation(assistantId = marianne, messageNodes = listOf(owner.toMessageNode())))
        val turn = hostTurn(state, mayShow = { false })
        turn.apply(state.value.currentMessages)
        assertFalse(turn.revealFailed())
        assertEquals(1, state.value.messageNodes.size)
    }

    // ---- who is ready: only a reply that will show as words ----

    @Test
    fun `a pass, a raised hand or a reaction is not a reply coming, words are`() {
        val names = mapOf(marianne to "Marianne", rex to "Rex", juno to "Juno")
        val chime = RoomCommit.judged(RoomWake(rex, false, WakeReason.CHIME, addressedBy = marianne))
        fun speaks(text: String, wake: RoomWake = chime) = RoomCommit.speaks(text, usedTools = false, wake = wake, selfName = "Rex", names = names)
        assertTrue(speaks("Gabala Garden is quieter, and cheaper too."))
        assertFalse(speaks("PASS"))
        assertFalse(speaks(""))
        assertFalse("a raised hand", speaks("PASS: the museum is closed on Mondays"))
        assertFalse(speaks("👍"))
        assertFalse(speaks("REACT: 👍"))
        assertFalse(speaks("Agreed."))
        assertTrue("a tool call always shows", RoomCommit.speaks("", usedTools = true, wake = chime, selfName = "Rex", names = names))
        // N2 (B7): the host may not pass, so its emoji is its answer; an explicit REACT is still a reaction.
        assertTrue("the host's emoji is its answer", speaks("👍", RoomWake(marianne, false, WakeReason.HOST)))
        assertFalse("the host's REACT is a reaction", speaks("REACT 👍", RoomWake(marianne, false, WakeReason.HOST)))
    }

    @Test
    fun `the rim lights the first waiting reply that will show as words`() = runBlocking {
        val queue = RoomRevealQueue()
        listOf(marianne, rex, juno).forEach { queue.join(it, RoomRevealQueue.Stream.HELD) }
        val typed = CompletableDeferred<Unit>()
        val first = async(Dispatchers.Default) { queue.awaitTurn(marianne); typed.await(); queue.done(marianne, true) }
        withTimeout(1_000) { while (queue.upNext().contains(marianne)) delay(5) }

        // Rex finished with a pass: waiting, but no rim.
        val second = async(Dispatchers.Default) { queue.awaitTurn(rex, ready = false); queue.done(rex, false) }
        withTimeout(1_000) { while (queue.upNext().firstOrNull() != rex) delay(5) }
        assertNull(queue.readyNext())

        val third = async(Dispatchers.Default) { queue.awaitTurn(juno, ready = true); queue.done(juno, true) }
        withTimeout(1_000) { while (queue.readyNext() != juno) delay(5) }
        assertEquals("the order is still the order they finished in", listOf(rex, juno), queue.upNext())

        typed.complete(Unit)
        withTimeout(1_000) { first.await(); second.await(); third.await() }
        assertNull(queue.readyNext())
    }

    @Test
    fun `a host's thinking waits for the floor like its words`() {
        val state = MutableStateFlow(Conversation(assistantId = marianne, messageNodes = listOf(owner.toMessageNode())))
        val turn = hostTurn(state, mayShow = { false })
        val id = Uuid.random()
        turn.apply(state.value.currentMessages + thinking(id, "Gabala or Sheki?", ""))
        assertNull(written(state, id))
        assertTrue(turn.shownIds().isEmpty())
    }

    @Test
    fun `a member that is not the host keeps its thinking off screen`() {
        val state = MutableStateFlow(Conversation(assistantId = marianne, messageNodes = listOf(owner.toMessageNode())))
        val turn = RoomMemberTurn(
            member = rex,
            wake = RoomWake(rex, false, WakeReason.CHIME, addressedBy = marianne),
            kind = RoomMemberTurn.Kind.HOP,
            anchorId = owner.id,
            write = { transform -> state.update(transform) },
        ).also { it.shapeInput(state.value.currentMessages) }
        val id = Uuid.random()
        turn.apply(state.value.currentMessages + thinking(id, "Hmm.", "").copy(speakerId = rex))
        assertNull(written(state, id))
    }
}
