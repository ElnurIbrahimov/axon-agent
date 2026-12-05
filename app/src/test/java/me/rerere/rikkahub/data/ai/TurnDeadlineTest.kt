package me.rerere.rikkahub.data.ai

import me.rerere.rikkahub.data.ai.limits.ToolRuntimeLimits
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * audit-2026-10-23 3.1 - the wall-clock turn budget used to restart on every re-entry. A turn
 * that hit the context limit re-entered generateText, computed a fresh `turnStartMs`, and got a
 * whole new budget; failover and the reflection retry did the same, so a nominal ten-minute turn
 * could run for thirty. The deadline is now computed once per user turn and carried through every
 * re-entry, and the loop asks `isTurnExpired(deadline, now)` instead of comparing an elapsed time
 * against a fixed budget.
 *
 * These are the arithmetic rules; the ChatService wiring that carries the deadline is verified by
 * reading (handleMessageComplete passes `turnDeadlineMs = turnDeadline` to the loop and to all
 * three re-entry calls).
 */
class TurnDeadlineTest {

    @Test
    fun `a fresh turn gets the whole budget`() {
        val deadline = turnDeadlineFrom(startedAtMs = 1_000L)
        assertEquals(1_000L + ToolRuntimeLimits.turnBudgetMs, deadline)
        assertFalse("a turn that just started is not expired", isTurnExpired(deadline, 1_000L))
    }

    @Test
    fun `the budget shrinks as the attempt runs`() {
        val deadline = turnDeadlineFrom(startedAtMs = 0L, budgetMs = 60_000L)
        assertEquals(60_000L, remainingTurnMs(deadline, 0L))
        assertEquals(30_000L, remainingTurnMs(deadline, 30_000L))
        assertEquals(1L, remainingTurnMs(deadline, 59_999L))
    }

    @Test
    fun `remaining never goes negative`() {
        val deadline = turnDeadlineFrom(startedAtMs = 0L, budgetMs = 1_000L)
        assertEquals(0L, remainingTurnMs(deadline, 5_000L))
    }

    @Test
    fun `a retry inherits the deadline instead of getting a new one`() {
        // The first attempt starts at t0 and computes its deadline once.
        val firstAttemptStart = 0L
        val deadline = turnDeadlineFrom(firstAttemptStart, budgetMs = 10 * 60_000L)

        // It burns 9 minutes, then hits the context limit and re-enters at t0 + 9min.
        val retryStart = 9 * 60_000L
        assertFalse("one minute of budget is left", isTurnExpired(deadline, retryStart))
        assertEquals(60_000L, remainingTurnMs(deadline, retryStart))

        // A per-call clock would have given the retry another full ten minutes; the absolute
        // deadline does not.
        val naiveRetryDeadline = turnDeadlineFrom(retryStart, budgetMs = 10 * 60_000L)
        assertTrue(
            "the inherited deadline expires long before a per-attempt one",
            deadline < naiveRetryDeadline,
        )
    }

    @Test
    fun `a third retry is already expired`() {
        val deadline = turnDeadlineFrom(startedAtMs = 0L, budgetMs = 10 * 60_000L)
        // context-limit retry at 9 min, failover at 10.5 min, reflection at 12 min
        assertTrue(isTurnExpired(deadline, 10L * 60_000L + 30_000L))
    }
}
