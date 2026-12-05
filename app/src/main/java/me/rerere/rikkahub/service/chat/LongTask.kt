package me.rerere.rikkahub.service.chat

import me.rerere.rikkahub.service.ContinueMode

/**
 * Long-task mode for one chat: the owner gives the task a time budget (and maybe a spend cap),
 * and a turn that stops on the step or time limit is continued automatically, from its own
 * wrap-up, until the task ends on its own or the budget runs out. Kept in memory: it lasts as
 * long as the app runs, which is as long as a turn can run anyway.
 */
data class LongTaskBudget(
    val startedElapsedMs: Long,
    val deadlineElapsedMs: Long,
    /** Spend cap in dollars for the whole task; null = no cap. */
    val capUsd: Double?,
    /** What the chat had cost when the task began; spend is counted from here. */
    val costAtStartUsd: Double,
    /** How many times the task has been continued. */
    val continues: Int = 0,
) {
    fun remainingMs(nowElapsedMs: Long): Long = (deadlineElapsedMs - nowElapsedMs).coerceAtLeast(0L)
}

enum class LongTaskStep {
    /** Pick the task up again. */
    CONTINUE,

    /** The turn ended for another reason (finished, stuck, failed, needs the owner). */
    IDLE,

    OUT_OF_TIME,
    OUT_OF_MONEY,

    /** A spend cap was set but the spend can't be measured (no price for the model). */
    UNPRICED,

    /** Continued [LONG_TASK_MAX_CONTINUES] times: something is wrong, stop for a look. */
    TOO_MANY,
}

/** Stops that mean "the limit cut it off", not "it is done" or "it is stuck". */
internal val LONG_TASK_RESUMABLE_STOPS = setOf("max_steps", "turn_budget")

internal const val LONG_TASK_MAX_CONTINUES = 40

/** The least time worth starting another stretch with. */
internal const val LONG_TASK_MIN_STRETCH_MS = 60_000L

/**
 * What to do after a turn ends in long-task mode. Loop guard, repeated tool errors and a
 * reflection that gave up are not continued: the agent is stuck, and more budget would only be
 * spent on the same wall. [spentUsd] is null when the spend can't be measured.
 */
internal fun longTaskNext(
    budget: LongTaskBudget,
    nowElapsedMs: Long,
    spentUsd: Double?,
    stopReason: String?,
    mode: ContinueMode?,
    gaveUp: Boolean = false,
): LongTaskStep = when {
    gaveUp || stopReason !in LONG_TASK_RESUMABLE_STOPS || mode == null -> LongTaskStep.IDLE
    // The time limit can cut an answer mid-text: that is continued as text.
    mode == ContinueMode.TEXT && stopReason != "turn_budget" -> LongTaskStep.IDLE
    budget.remainingMs(nowElapsedMs) < LONG_TASK_MIN_STRETCH_MS -> LongTaskStep.OUT_OF_TIME
    budget.capUsd != null && spentUsd == null -> LongTaskStep.UNPRICED
    budget.capUsd != null && spentUsd != null && spentUsd >= budget.capUsd -> LongTaskStep.OUT_OF_MONEY
    budget.continues >= LONG_TASK_MAX_CONTINUES -> LongTaskStep.TOO_MANY
    else -> LongTaskStep.CONTINUE
}

/** The turn's deadline: the usual one, but never past the task's own. */
internal fun longTaskTurnDeadline(defaultDeadlineMs: Long, budget: LongTaskBudget?): Long =
    budget?.let { minOf(defaultDeadlineMs, it.deadlineElapsedMs) } ?: defaultDeadlineMs

/**
 * True when a turn's end also ends the chat's shell "Allow for this task" grants: nothing waits for
 * his answer and the chat is not in long-task mode, whose rounds are one task (the task's own end
 * ends them).
 */
internal fun shellGrantsEndWithTurn(waitsForAnswer: Boolean, inLongTask: Boolean): Boolean =
    !waitsForAnswer && !inLongTask
