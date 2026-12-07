package me.rerere.rikkahub.room

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * A3, replies arrive alive: words held back while a reply might still be a pass type in when the
 * turn ends instead of popping in whole; the host's thinking shows as it comes, as in a 1:1 chat.
 * With reduced motion a reply appears whole.
 */
class RoomRepliesAliveTest {

    private val marianne = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001")
    private val rex = Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002")
    private val juno = Uuid.parse("cccccccc-0000-0000-0000-000000000003")

    // ---- how long a reply types in ----

    @Test
    fun `a held reply types in over 0_6 to 1_2 s, longer for a longer reply`() {
        assertEquals(600L, RoomVisibility.typeInMs("Gabala Garden is quieter.".length))
        assertEquals(1_200L, RoomVisibility.typeInMs(800))
        assertEquals("never slower than 1.2 s", 1_200L, RoomVisibility.typeInMs(6_000))
        val medium = RoomVisibility.typeInMs(300)
        assertTrue("a few sentences: $medium", medium in 700L..1_000L)

        var last = 0L
        for (chars in RoomVisibility.TYPE_IN_MIN_CHARS..3_000 step 7) {
            val ms = RoomVisibility.typeInMs(chars)
            assertTrue("$chars chars: $ms ms", ms in 600L..1_200L)
            assertTrue("$chars chars: never shorter for a longer reply", ms >= last)
            last = ms
        }
    }

    @Test
    fun `a word or two shows whole, and with reduced motion every reply does`() {
        assertEquals(0L, RoomVisibility.typeInMs("Yes.".length))
        assertEquals(0L, RoomVisibility.typeInMs(0))
        assertEquals(0L, RoomVisibility.typeInMs(400, reducedMotion = true))
        assertEquals(0L, RoomVisibility.typeInMs(4_000, reducedMotion = true))
    }

    // ---- the host's thinking ----

    @Test
    fun `the host's thinking shows as it comes, a member that may pass keeps its hold`() {
        assertTrue(RoomVisibility.showsThinking(WakeReason.HOST))
        assertTrue("one named member answers him", RoomVisibility.showsThinking(WakeReason.MENTIONED))
        assertTrue(RoomVisibility.showsThinking(WakeReason.REPLY))
        assertFalse("a hand-off may pass", RoomVisibility.showsThinking(WakeReason.ADDRESSED))
        assertFalse("a member taking its own turn may pass", RoomVisibility.showsThinking(WakeReason.CHIME))
        assertFalse("a hello may pass", RoomVisibility.showsThinking(WakeReason.WAVE))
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
    fun `a pass, an older raised hand or a reaction is not a reply coming, words are`() {
        val names = mapOf(marianne to "Marianne", rex to "Rex", juno to "Juno")
        val chime = RoomCommit.judged(RoomWake(rex, false, WakeReason.CHIME, addressedBy = marianne))
        fun speaks(text: String, wake: RoomWake = chime) =
            RoomCommit.decide(text, usedTools = false, wake = wake, selfName = "Rex", names = names, committed = emptyList()) == CommitDecision.Post
        assertTrue(speaks("Gabala Garden is quieter, and cheaper too."))
        assertFalse(speaks("PASS"))
        assertFalse(speaks(""))
        assertFalse("an older raised hand is a pass", speaks("PASS: the museum is closed on Mondays"))
        assertFalse(speaks("👍"))
        assertFalse(speaks("REACT: 👍"))
        assertFalse(speaks("Agreed."))
        assertEquals(
            "a tool call always shows",
            CommitDecision.Post,
            RoomCommit.decide("", usedTools = true, wake = chime, selfName = "Rex", names = names, committed = emptyList()),
        )
        // N2 (B7): the host may not pass, so its emoji is its answer; an explicit REACT is still a reaction.
        assertTrue("the host's emoji is its answer", speaks("👍", RoomWake(marianne, false, WakeReason.HOST)))
        assertFalse("the host's REACT is a reaction", speaks("REACT 👍", RoomWake(marianne, false, WakeReason.HOST)))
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
