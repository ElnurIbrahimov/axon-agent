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
import me.rerere.rikkahub.data.model.removeRoomMessages
import me.rerere.rikkahub.data.model.stampFailedById
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.data.model.upsertRoomMessages
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import kotlin.uuid.Uuid

/**
 * Members writing into one room: each writes only its own messages, by id; nothing becomes a
 * "version" of someone else's reply; a pass never appears. The engine runs a team step's members
 * at once, a message's members in turn (one at a time, each after the one before it is done), and
 * the hand-offs one at a time, within their limits.
 */
class RoomParallelTest {

    private val marianne = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001")
    private val rex = Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002")
    private val juno = Uuid.parse("cccccccc-0000-0000-0000-000000000003")

    private val owner = UIMessage.user("Where should we stay in Gabala?")
    private fun room() = Conversation(assistantId = marianne, messageNodes = listOf(owner.toMessageNode()))

    private fun reply(member: Uuid, text: String, id: Uuid) =
        UIMessage(id = id, role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text(text)), speakerId = member)

    private fun turn(state: MutableStateFlow<Conversation>, member: Uuid, kind: RoomMemberTurn.Kind = RoomMemberTurn.Kind.WAVE) =
        RoomMemberTurn(
            member = member,
            wake = RoomWake(member, false, WakeReason.WAVE),
            kind = kind,
            anchorId = owner.id,
            write = { transform -> state.update(transform) },
        )

    @Test
    fun `three members streaming at once never create a version, and order follows first visible words`() {
        val state = MutableStateFlow(room())
        val (m, r, j) = listOf(Uuid.random(), Uuid.random(), Uuid.random())
        val tm = turn(state, marianne)
        val tr = turn(state, rex)
        val tj = turn(state, juno)
        val input = state.value.currentMessages
        listOf(tm, tr, tj).forEach { it.shapeInput(input) }

        // Rex speaks first, Marianne second; Juno is still under the hold.
        tr.apply(input + reply(rex, "Gabala Garden is quieter", r))
        tm.apply(input + reply(marianne, "Qafq", m))
        tj.apply(input + reply(juno, "PA", j))
        tm.apply(input + reply(marianne, "Qafqaz Riviera, on the lake", m))
        tj.apply(input + reply(juno, "PASS", j))

        val nodes = state.value.messageNodes
        assertEquals(3, nodes.size)
        assertTrue(nodes.all { it.messages.size == 1 })
        assertEquals(listOf(owner.id, r, m), nodes.map { it.currentMessage.id })
        assertFalse("a pass never reaches the screen", nodes.any { it.currentMessage.id == j })
    }

    @Test
    fun `a wave member sees only the owner's message, a hand-off sees everyone`() {
        val state = MutableStateFlow(room())
        val early = reply(rex, "Riviera is great", Uuid.random())
        state.update { it.upsertRoomMessages(listOf(early)) }
        val wave = turn(state, juno).shapeInput(state.value.currentMessages)
        assertEquals(listOf(owner.id), wave.map { it.id })
        val hop = turn(state, juno, RoomMemberTurn.Kind.HOP).shapeInput(state.value.currentMessages)
        assertEquals(listOf(owner.id, early.id), hop.map { it.id })
    }

    @Test
    fun `a resumed member's parked message goes last and a busy colleague's is left out`() {
        val state = MutableStateFlow(room())
        val parked = reply(rex, "Booking…", Uuid.random())
        val later = reply(juno, "I'd wait", Uuid.random())
        state.update { it.upsertRoomMessages(listOf(parked, later)) }
        val resume = RoomMemberTurn(
            member = rex,
            wake = RoomWake(rex, false, WakeReason.CONTINUED),
            kind = RoomMemberTurn.Kind.RESUME,
            anchorId = null,
            ownOpen = setOf(parked.id),
            write = { transform -> state.update(transform) },
        )
        assertEquals(listOf(owner.id, later.id, parked.id), resume.shapeInput(state.value.currentMessages).map { it.id })

        val busy = RoomMemberTurn(
            member = marianne,
            wake = RoomWake(marianne, false, WakeReason.ADDRESSED),
            kind = RoomMemberTurn.Kind.HOP,
            anchorId = owner.id,
            excludedNow = { setOf(later.id) },
            write = { transform -> state.update(transform) },
        )
        assertFalse(busy.shapeInput(state.value.currentMessages).any { it.id == later.id })
    }

    @Test
    fun `a colleague's call still waiting on an approval is never in another member's input`() {
        val state = MutableStateFlow(room())
        val parked = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Tool(
                    toolCallId = "t1", toolName = "send_sms", input = "{}",
                    approvalState = me.rerere.ai.ui.ToolApprovalState.Pending,
                )
            ),
            speakerId = juno,
        )
        state.update { it.upsertRoomMessages(listOf(parked)) }
        val hop = turn(state, rex, RoomMemberTurn.Kind.HOP).shapeInput(state.value.currentMessages)
        assertFalse(hop.any { it.id == parked.id })
    }

    @Test
    fun `a short answer appears at the end, a pass shown early is taken back, a failure marks only its own reply`() {
        val state = MutableStateFlow(room())
        val id = Uuid.random()
        val short = turn(state, rex)
        short.shapeInput(state.value.currentMessages)
        short.apply(state.value.currentMessages + reply(rex, "Yes.", id))
        assertFalse(state.value.messageNodes.any { it.currentMessage.id == id })
        short.reveal()
        assertTrue(state.value.messageNodes.any { it.currentMessage.id == id })

        state.update { it.removeRoomMessages(setOf(id)) }
        assertEquals(1, state.value.messageNodes.size)

        val a = reply(rex, "half of an answer", Uuid.random())
        val b = reply(juno, "a whole answer", Uuid.random())
        state.update { it.upsertRoomMessages(listOf(a, b)).stampFailedById(a.id) }
        assertEquals("failed", state.value.currentMessages.first { it.id == a.id }.stopReason)
        assertEquals(null, state.value.currentMessages.first { it.id == b.id }.stopReason)
    }

    // ---- the engine ----

    private class FakeRoom(
        private val replies: Map<Uuid, String>,
        private val gates: Map<Uuid, CompletableDeferred<Unit>> = emptyMap(),
        private val failing: Set<Uuid> = emptySet(),
        val allowHops: Boolean = true,
        /** The members who answer in turn after the wave ([RoomTurnQueue]). */
        waiting: List<RoomRoundEngine.MemberRun> = emptyList(),
        private val budget: () -> Boolean = { true },
    ) : RoomRoundEngine.Hooks {
        val started: MutableList<Uuid> = Collections.synchronizedList(mutableListOf())
        val reasons: MutableList<WakeReason> = Collections.synchronizedList(mutableListOf())
        /** "start Name" and "end Name", in the order they happened. */
        val events: MutableList<String> = Collections.synchronizedList(mutableListOf())
        private val queue = RoomTurnQueue(waiting)
        val names = mapOf(
            Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001") to "Marianne",
            Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002") to "Rex",
            Uuid.parse("cccccccc-0000-0000-0000-000000000003") to "Juno",
        )

        override suspend fun runMember(request: RoomRoundEngine.MemberRun): MemberTurnResult {
            val member = request.wake.member
            started += member
            reasons += request.wake.reason
            events += "start ${names[member]}"
            try {
                gates[member]?.await()
                if (member in failing) error("no model")
                val text = replies[member].orEmpty()
                return MemberTurnResult(member, request.wake, if (text == "PASS") TurnOutcome.Passed else TurnOutcome.Spoke, Uuid.random(), text)
            } finally {
                events += "end ${names[member]}"
            }
        }

        override fun detect(result: MemberTurnResult): HopDetection {
            val detected = RoomHop.detect(result.text, result.member, names.keys.toList(), names, "Sam")
            // As in the room: a member who took its turn after reading the question is not asked it again.
            if (detected is HopDetection.Hop) {
                val askedAt = started.lastIndexOf(result.member)
                if (detected.target in started.drop(askedAt + 1)) return HopDetection.None
            }
            return detected
        }

        override fun budgetAllows(): Boolean = budget()

        override val agentTalk: Boolean get() = allowHops

        override suspend fun nextPhase(results: List<MemberTurnResult>): List<RoomRoundEngine.MemberRun> {
            val asked = results.lastOrNull()?.takeIf { agentTalk && it.outcome == TurnOutcome.Spoke }?.let { detect(it) as? HopDetection.Hop }
            return listOfNotNull(queue.next(results, asked))
        }
    }

    private fun waveOf(vararg members: Uuid) =
        members.map { RoomRoundEngine.MemberRun(RoomWake(it, false, WakeReason.WAVE)) }

    @Test
    fun `everyone starts before anyone finishes and one failure cancels nobody`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val room = FakeRoom(
            replies = mapOf(marianne to "Riviera.", juno to "Garden."),
            gates = mapOf(marianne to gate, rex to gate, juno to gate),
            failing = setOf(rex),
        )
        val engine = RoomRoundEngine(room, Dispatchers.Default)
        val round = async { engine.run(waveOf(marianne, rex, juno)) }
        withTimeout(5_000) { while (room.started.size < 3) delay(5) }
        gate.complete(Unit)
        val outcome = withTimeout(5_000) { round.await() }
        assertEquals(3, outcome.results.size)
        assertTrue(outcome.results.single { it.member == rex }.outcome is TurnOutcome.Failed)
        assertEquals(2, outcome.results.count { it.outcome == TurnOutcome.Spoke })
    }

    @Test
    fun `hand-offs run after the wave, one at a time, and stop at the limit with the rest on offer`() = runBlocking {
        val room = FakeRoom(
            replies = mapOf(
                marianne to "Riviera. @Rex can you check Saturday?",
                rex to "140 AZN. @Juno can you check Sunday?",
                juno to "95 AZN. @Marianne can you book it?",
            ),
        )
        val outcome = withTimeout(5_000) {
            RoomRoundEngine(room, Dispatchers.Default).run(waveOf(marianne), RoomHopGuard(budget = 2))
        }
        assertEquals(listOf(marianne, rex, juno), room.started.toList())
        assertEquals(2, outcome.hopsUsed)
        assertEquals(1, outcome.leftOver.size)
        assertEquals(marianne, outcome.leftOver.single().to)
    }

    private fun hostFirst() = listOf(RoomRoundEngine.MemberRun(RoomWake(marianne, false, WakeReason.HOST, othersDue = true)))

    private fun inTurn(vararg members: Uuid) =
        members.map { RoomRoundEngine.MemberRun(RoomWake(it, false, WakeReason.CHIME, addressedBy = marianne), kind = RoomMemberTurn.Kind.HOP) }

    @Test
    fun `members answering in turn go one at a time, each after the one before it is done`() = runBlocking {
        val room = FakeRoom(
            replies = mapOf(marianne to "Riviera.", rex to "Garden, it's quieter.", juno to "PASS"),
            waiting = inTurn(rex, juno),
        )
        val outcome = withTimeout(5_000) { RoomRoundEngine(room, Dispatchers.Default).run(hostFirst()) }
        assertEquals(
            listOf("start Marianne", "end Marianne", "start Rex", "end Rex", "start Juno", "end Juno"),
            room.events.toList(),
        )
        assertEquals(listOf(WakeReason.HOST, WakeReason.CHIME, WakeReason.CHIME), room.reasons.toList())
        assertEquals(listOf(TurnOutcome.Spoke, TurnOutcome.Spoke, TurnOutcome.Passed), outcome.results.map { it.outcome })
        assertEquals(0, outcome.hopsUsed)
    }

    @Test
    fun `a member asked by name answers next, and is not asked it again after the round`() = runBlocking {
        val room = FakeRoom(
            replies = mapOf(marianne to "Riviera. Juno, you were there?", rex to "Garden.", juno to "Yes, lovely."),
            waiting = inTurn(rex, juno),
        )
        val outcome = withTimeout(5_000) { RoomRoundEngine(room, Dispatchers.Default).run(hostFirst()) }
        assertEquals(listOf(marianne, juno, rex), room.started.toList())
        assertEquals(listOf(WakeReason.HOST, WakeReason.ADDRESSED, WakeReason.CHIME), room.reasons.toList())
        assertEquals("no hand-off was spent on it", 0, outcome.hopsUsed)
    }

    @Test
    fun `the round's phases cap how many answer in turn`() = runBlocking {
        val room = FakeRoom(replies = mapOf(marianne to "Riviera.", rex to "Garden.", juno to "Sheki."), waiting = inTurn(rex, juno))
        withTimeout(5_000) { RoomRoundEngine(room, Dispatchers.Default).run(hostFirst(), maxPhases = 2) }
        assertEquals(listOf(marianne, rex), room.started.toList())
    }

    @Test
    fun `past today's budget nobody else starts`() = runBlocking {
        val room = FakeRoom(replies = mapOf(marianne to "Riviera."), waiting = inTurn(rex, juno), budget = { false })
        val outcome = withTimeout(5_000) { RoomRoundEngine(room, Dispatchers.Default).run(hostFirst()) }
        assertEquals(listOf(marianne), room.started.toList())
        assertTrue(outcome.budgetStopped)
    }

    @Test
    fun `the owner cutting in drops the members still waiting their turn`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val room = FakeRoom(replies = mapOf(marianne to "Riviera."), gates = mapOf(marianne to gate), waiting = inTurn(rex, juno))
        val engine = RoomRoundEngine(room, Dispatchers.Default)
        val round = async { engine.run(hostFirst()) }
        withTimeout(5_000) { while (room.started.isEmpty()) delay(5) }
        engine.interrupt()
        gate.complete(Unit)
        val outcome = withTimeout(5_000) { round.await() }
        assertTrue(outcome.interrupted)
        assertEquals(listOf(marianne), room.started.toList())
    }

    @Test
    fun `agent talk off means no hand-offs`() = runBlocking {
        val room = FakeRoom(replies = mapOf(marianne to "@Rex can you check?"), allowHops = false)
        val outcome = withTimeout(5_000) { RoomRoundEngine(room, Dispatchers.Default).run(waveOf(marianne)) }
        assertEquals(listOf(marianne), room.started.toList())
        assertEquals(0, outcome.hopsUsed)
    }

    @Test
    fun `the owner cutting in drops the hand-offs`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val room = FakeRoom(replies = mapOf(marianne to "@Rex can you check?"), gates = mapOf(marianne to gate))
        val engine = RoomRoundEngine(room, Dispatchers.Default)
        val round = async { engine.run(waveOf(marianne)) }
        withTimeout(5_000) { while (room.started.isEmpty()) delay(5) }
        engine.interrupt()
        gate.complete(Unit)
        val outcome = withTimeout(5_000) { round.await() }
        assertTrue(outcome.interrupted)
        assertEquals(listOf(marianne), room.started.toList())
    }

    @Test
    fun `an owner message just before the round starts still drops the hand-offs`() = runBlocking {
        // Scenario S3 (R3.3): the owner typed while the wave was being prepared, before run()
        // opened its channel. The interrupt was dropped and the hand-off ran over the owner.
        // Repeated: whether a member's coroutine has begun when the interrupt is read is a race,
        // and one cancelled before it began never reported back, so the round hung.
        repeat(50) {
            val room = FakeRoom(replies = mapOf(marianne to "@Rex can you check?"))
            val engine = RoomRoundEngine(room, Dispatchers.Default)
            engine.interrupt()
            val outcome = withTimeout(5_000) { engine.run(waveOf(marianne)) }
            assertTrue(outcome.interrupted)
            assertFalse("the hand-off never runs", rex in room.started)
            assertEquals(1, outcome.results.size)
        }
    }

    @Test
    fun `continuing runs the left-over hand-offs first`() = runBlocking {
        val room = FakeRoom(replies = mapOf(rex to "Done."))
        val outcome = withTimeout(5_000) {
            RoomRoundEngine(room, Dispatchers.Default).run(
                wave = emptyList(),
                pendingHops = listOf(HopRequest(marianne, rex, "check Saturday?", null)),
            )
        }
        assertEquals(listOf(rex), room.started.toList())
        assertEquals(1, outcome.hopsUsed)
    }
}
