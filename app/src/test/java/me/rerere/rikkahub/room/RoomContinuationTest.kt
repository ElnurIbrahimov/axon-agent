package me.rerere.rikkahub.room

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * audit/2026-10-29 room-4 - the second round.
 *
 * The continuation is the only place work can be finished without the user saying anything, so its
 * bounds are the whole safety story: it wakes owners rather than the roster, it never chains, and a
 * parked task goes to the host because "still waiting" is not progress.
 */
class RoomContinuationTest {

    private val host = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001")
    private val coder = Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002")
    private val writer = Uuid.parse("cccccccc-0000-0000-0000-000000000003")
    private val researcher = Uuid.parse("dddddddd-0000-0000-0000-000000000004")

    private fun plan(
        claimed: List<Pair<Uuid, String>> = emptyList(),
        blocked: List<Pair<Uuid, String>> = emptyList(),
        spoken: Set<Uuid> = emptySet(),
    ) = RoomScheduler.planContinuation(
        claimed = claimed,
        blocked = blocked,
        host = host,
        spokenThisRound = spoken,
    )

    @Test
    fun `a clean board produces no second round`() {
        assertTrue(plan().isEmpty())
    }

    @Test
    fun `owners of claimed work are woken`() {
        val wakes = plan(claimed = listOf(coder to "parser", writer to "docs"))
        assertEquals(listOf(coder, writer), wakes.map { it.member })
        assertEquals(WakeReason.CONTINUED, wakes.first().reason)
        assertTrue("the last continuation wake closes the round", wakes.last().isLast)
        assertTrue("the members that already spoke in the last round are not repeated", wakes.size == 2)
    }

    @Test
    fun `a member that already spoke this round is not woken for its own task`() {
        // It had its turn and did not close the task; repeating the same turn changes nothing.
        assertTrue(plan(claimed = listOf(coder to "parser"), spoken = setOf(coder)).isEmpty())
    }

    @Test
    fun `the host is not woken for work it owns itself`() {
        assertTrue(plan(claimed = listOf(host to "decide the schema")).isEmpty())
    }

    @Test
    fun `parked work wakes the host instead of its owner`() {
        val wakes = plan(blocked = listOf(writer to "needs a token"))
        assertEquals(listOf(host), wakes.map { it.member })
        assertEquals(WakeReason.CONTINUED, wakes.first().reason)
    }

    @Test
    fun `the host is woken for parked work even if it already spoke`() {
        // A decision is exactly what the host has not done yet, so the usual skip does not apply.
        val wakes = plan(blocked = listOf(writer to "needs a token"), spoken = setOf(host))
        assertEquals(listOf(host), wakes.map { it.member })
    }

    @Test
    fun `the continuation never exceeds the round cap`() {
        val wakes = plan(
            claimed = listOf(coder to "a", writer to "b", researcher to "c", host to "d"),
        )
        assertTrue(wakes.size <= RoomScheduler.MAX_WAKES_PER_ROUND)
    }

    @Test
    fun `each owner appears once even with several tasks`() {
        val wakes = plan(claimed = listOf(coder to "a", coder to "b", writer to "c"))
        assertEquals(listOf(coder, writer), wakes.map { it.member })
    }
}
