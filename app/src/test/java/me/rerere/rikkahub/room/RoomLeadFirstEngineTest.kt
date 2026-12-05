package me.rerere.rikkahub.room

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import kotlin.uuid.Uuid

/**
 * The round engine, lead first: the lead runs alone, the chime-ins start once its answer is final
 * (after the pick, which may still be running), hand-offs come last; and an owner message that
 * cuts in drops every member with nothing on screen yet.
 */
class RoomLeadFirstEngineTest {

    private val marianne = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001")
    private val rex = Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002")
    private val juno = Uuid.parse("cccccccc-0000-0000-0000-000000000003")
    private val names = mapOf(marianne to "Marianne", rex to "Rex", juno to "Juno")

    private class Room(
        private val replies: Map<Uuid, String>,
        private val gates: Map<Uuid, CompletableDeferred<Unit>> = emptyMap(),
        private val names: Map<Uuid, String>,
        /** Lead first: the chime-ins after the lead, released by [pick]. */
        private val chimes: List<Uuid> = emptyList(),
        private val pick: CompletableDeferred<Unit>? = null,
        /** Members with something on screen. */
        val shown: MutableSet<Uuid> = Collections.synchronizedSet(mutableSetOf()),
    ) : RoomRoundEngine.Hooks {
        val events: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val startedNow: MutableSet<Uuid> = Collections.synchronizedSet(mutableSetOf())
        private var chimed = false
        var phasesAsked = 0

        override suspend fun runMember(request: RoomRoundEngine.MemberRun): MemberTurnResult {
            val member = request.wake.member
            events += "start ${names[member]} ${request.wake.reason}"
            startedNow += member
            gates[member]?.await()
            events += "end ${names[member]}"
            return MemberTurnResult(member, request.wake, TurnOutcome.Spoke, Uuid.random(), replies[member].orEmpty())
        }

        override fun detect(result: MemberTurnResult): HopDetection =
            RoomHop.detect(result.text, result.member, names.keys.toList(), names, "Sam")

        override fun budgetAllows(): Boolean = true

        override val agentTalk: Boolean = true

        override fun hasShown(member: Uuid): Boolean = member in shown

        override suspend fun nextPhase(results: List<MemberTurnResult>): List<RoomRoundEngine.MemberRun> {
            phasesAsked++
            if (chimed || chimes.isEmpty()) return emptyList()
            chimed = true
            pick?.await()
            val lead = results.first()
            return chimes.map {
                RoomRoundEngine.MemberRun(
                    wake = RoomWake(it, isLast = false, reason = WakeReason.CHIME, addressedBy = lead.member),
                    kind = RoomMemberTurn.Kind.HOP,
                    hopSource = lead.messageId,
                )
            }
        }
    }

    private fun lead(member: Uuid) = listOf(RoomRoundEngine.MemberRun(RoomWake(member, isLast = false, reason = WakeReason.HOST)))

    @Test
    fun `the lead answers alone, the chime-ins start after it, hand-offs come last`() = runBlocking {
        val room = Room(
            replies = mapOf(
                marianne to "Riviera, on the lake.",
                rex to "Book early. @Juno can you check Saturday?",
                juno to "PASS",
            ),
            names = names,
            chimes = listOf(rex, juno),
        )
        val outcome = withTimeout(5_000) { RoomRoundEngine(room, Dispatchers.Default).run(lead(marianne)) }
        val events = room.events.toList()
        assertEquals(events.toString(), listOf("start Marianne HOST", "end Marianne"), events.take(2))
        assertEquals(
            events.toString(),
            setOf("start Rex CHIME", "start Juno CHIME"),
            events.drop(2).take(4).filter { it.startsWith("start") }.toSet(),
        )
        assertEquals("the hand-off from a chime-in runs after the chime-ins", "start Juno ADDRESSED", events.drop(6).first())
        assertEquals(1, outcome.hopsUsed)
        assertEquals(
            listOf(WakeReason.HOST, WakeReason.CHIME, WakeReason.CHIME, WakeReason.ADDRESSED),
            outcome.results.map { it.wake.reason },
        )
    }

    @Test
    fun `the chime-ins wait for the pick, the lead does not`() = runBlocking {
        val pick = CompletableDeferred<Unit>()
        val room = Room(replies = mapOf(marianne to "Riviera.", rex to "Garden is cheaper."), names = names, chimes = listOf(rex), pick = pick)
        val round = async { RoomRoundEngine(room, Dispatchers.Default).run(lead(marianne)) }
        withTimeout(5_000) { while (room.events.size < 2) delay(5) }
        assertEquals("the lead answered while the pick ran", listOf("start Marianne HOST", "end Marianne"), room.events.toList())
        delay(50)
        assertFalse(rex in room.startedNow)
        pick.complete(Unit)
        val outcome = withTimeout(5_000) { round.await() }
        assertEquals(listOf(marianne, rex), outcome.results.map { it.member })
    }

    @Test
    fun `the owner cutting in while the lead writes - no chime-ins answer the old message`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val room = Room(
            replies = mapOf(marianne to "Riviera."),
            gates = mapOf(marianne to gate),
            names = names,
            chimes = listOf(rex, juno),
            shown = Collections.synchronizedSet(mutableSetOf(marianne)),
        )
        val engine = RoomRoundEngine(room, Dispatchers.Default)
        val round = async { engine.run(lead(marianne)) }
        withTimeout(5_000) { while (marianne !in room.startedNow) delay(5) }
        engine.interrupt()
        delay(20)
        gate.complete(Unit)
        val outcome = withTimeout(5_000) { round.await() }
        assertTrue(outcome.interrupted)
        assertEquals("the lead already on screen finishes", TurnOutcome.Spoke, outcome.results.single { it.member == marianne }.outcome)
        assertFalse(rex in room.startedNow)
        assertFalse(juno in room.startedNow)
        assertEquals(0, room.phasesAsked)
    }

    @Test
    fun `the owner cutting in drops started members that have shown nothing yet`() = runBlocking {
        // "wait, I meant…": every cloud member had already started, so the whole wave used to
        // answer the old message in full.
        val gate = CompletableDeferred<Unit>()
        val room = Room(
            replies = mapOf(marianne to "Riviera.", rex to "Garden.", juno to "Sheki."),
            gates = mapOf(marianne to gate, rex to gate, juno to gate),
            names = names,
            shown = Collections.synchronizedSet(mutableSetOf(marianne)),
        )
        val engine = RoomRoundEngine(room, Dispatchers.Default)
        val wave = listOf(marianne, rex, juno).map { RoomRoundEngine.MemberRun(RoomWake(it, isLast = false, reason = WakeReason.WAVE)) }
        val round = async { engine.run(wave) }
        withTimeout(5_000) { while (room.startedNow.size < 3) delay(5) }
        engine.interrupt()
        delay(50)
        gate.complete(Unit)
        val outcome = withTimeout(5_000) { round.await() }
        assertTrue(outcome.interrupted)
        assertEquals(TurnOutcome.Stopped, outcome.results.single { it.member == rex }.outcome)
        assertEquals(TurnOutcome.Stopped, outcome.results.single { it.member == juno }.outcome)
        assertFalse("a dropped member never finishes its answer to the old message", room.events.contains("end Rex"))
        assertTrue(marianne !in outcome.results.filter { it.outcome == TurnOutcome.Stopped }.map { it.member })
    }

    @Test
    fun `an owner message while the pick is still out stops the chime-ins from starting`() = runBlocking {
        val pick = CompletableDeferred<Unit>()
        val room = Room(replies = mapOf(marianne to "Riviera."), names = names, chimes = listOf(rex), pick = pick)
        val engine = RoomRoundEngine(room, Dispatchers.Default)
        val round = async { engine.run(lead(marianne)) }
        withTimeout(5_000) { while (room.phasesAsked == 0) delay(5) }
        engine.interrupt()
        delay(20)
        pick.complete(Unit)
        val outcome = withTimeout(5_000) { round.await() }
        assertTrue(outcome.interrupted)
        assertFalse(rex in room.startedNow)
    }
}
