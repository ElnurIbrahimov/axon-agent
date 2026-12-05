package me.rerere.rikkahub.service.chat

import me.rerere.rikkahub.service.ContinueMode
import org.junit.Assert.assertEquals
import org.junit.Test

/** Long-task mode continues a turn the limits cut off, and only while the budget lasts. */
class LongTaskTest {

    private val budget = LongTaskBudget(
        startedElapsedMs = 0L,
        deadlineElapsedMs = 60 * 60_000L,
        capUsd = 3.0,
        costAtStartUsd = 1.0,
    )

    private fun next(
        b: LongTaskBudget = budget,
        now: Long = 10 * 60_000L,
        spent: Double? = 0.5,
        stop: String? = "max_steps",
        mode: ContinueMode? = ContinueMode.TASK,
    ) = longTaskNext(b, now, spent, stop, mode)

    @Test
    fun `a turn cut off by the step or time limit is continued`() {
        assertEquals(LongTaskStep.CONTINUE, next(stop = "max_steps"))
        assertEquals(LongTaskStep.CONTINUE, next(stop = "turn_budget"))
    }

    @Test
    fun `a finished, stuck or failed turn is left alone`() {
        assertEquals(LongTaskStep.IDLE, next(stop = null))
        assertEquals(LongTaskStep.IDLE, next(stop = "loop_guard"))
        assertEquals(LongTaskStep.IDLE, next(stop = "tool_errors"))
        assertEquals(LongTaskStep.IDLE, next(stop = "failed"))
        assertEquals(
            "the app's own check gave up",
            LongTaskStep.IDLE,
            longTaskNext(budget, 10 * 60_000L, 0.5, "max_steps", ContinueMode.TASK, gaveUp = true),
        )
        // Text cut by a limit other than time is not this mode's business.
        assertEquals(LongTaskStep.IDLE, next(stop = "max_steps", mode = ContinueMode.TEXT))
    }

    @Test
    fun `an answer the time limit cut mid-text is continued as text`() {
        assertEquals(LongTaskStep.CONTINUE, next(stop = "turn_budget", mode = ContinueMode.TEXT))
    }

    @Test
    fun `the budget ends it`() {
        assertEquals(LongTaskStep.OUT_OF_TIME, next(now = 59 * 60_000L + 30_000L))
        assertEquals(LongTaskStep.OUT_OF_MONEY, next(spent = 3.0))
        assertEquals(LongTaskStep.CONTINUE, next(b = budget.copy(capUsd = null), spent = 50.0))
        // A cap that can't be measured (no price) ends it; without a cap, time still bounds it.
        assertEquals(LongTaskStep.UNPRICED, next(spent = null))
        assertEquals(LongTaskStep.CONTINUE, next(b = budget.copy(capUsd = null), spent = null))
        assertEquals(LongTaskStep.TOO_MANY, next(b = budget.copy(continues = LONG_TASK_MAX_CONTINUES)))
    }

    @Test
    fun `a turn never runs past the task's deadline`() {
        assertEquals(1_000L, longTaskTurnDeadline(1_000L, budget))
        assertEquals(budget.deadlineElapsedMs, longTaskTurnDeadline(budget.deadlineElapsedMs + 5L, budget))
        assertEquals(7L, longTaskTurnDeadline(7L, null))
    }
}
