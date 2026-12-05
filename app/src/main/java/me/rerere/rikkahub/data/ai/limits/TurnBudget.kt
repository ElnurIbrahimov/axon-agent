package me.rerere.rikkahub.data.ai.limits

/**
 * One source for every wall-clock cap, derived from the
 * user-configured turn budget ([ToolRuntimeLimits.turnBudgetMs], Settings -> Termux,
 * default 10 min, 1-60 min).
 *
 * Previously the caps were independent constants that silently contradicted each other:
 * cron waited 9 min for a turn budget defaulting to 10 min (and configurable to 60),
 * a sub-agent declared a 30 min timeout its child turn could never use, and tool-envelope
 * floors exceeded the budget outright. The rules now:
 *
 *  - cron waits for its turn for the whole turn budget when the worker runs as a foreground
 *    service, and for `min(turn budget, 9 min)` when Android refused that - never longer than
 *    the turn can legally run, and never past WorkManager's ~10 min non-foreground ceiling;
 *  - a sub-agent's declared timeout is clamped to the child turn budget (the wait cannot
 *    outlive the thing it waits for);
 *  - a tool envelope never outlives the turn budget.
 *
 * All functions are pure reads of the volatile settings value, so a mid-session budget
 * change is honoured by the next turn/run.
 */
object TurnBudget {

    /** WorkManager stops a non-foreground CoroutineWorker at ~10 min; a run not promoted stays under it. */
    const val CRON_WORKER_CEILING_MS: Long = 9L * 60_000L

    private const val MIN_WAIT_MS: Long = 60_000L

    /** The configured turn budget (may change at runtime when the user edits Settings). */
    fun turnMs(): Long = ToolRuntimeLimits.turnBudgetMs

    /**
     * How long cron waits for its LLM turn before recording `timed_out` and stopping it. A run
     * [promoted] to a foreground service is past WorkManager's ceiling and gets the whole turn.
     */
    fun cronLlmWaitMs(promoted: Boolean = false): Long =
        (if (promoted) turnMs() else minOf(turnMs(), CRON_WORKER_CEILING_MS)).coerceAtLeast(MIN_WAIT_MS)

    /**
     * Effective wait for a sub-agent run: the declared timeout cannot outlive the child
     * turn budget it is waiting for.
     */
    fun subAgentWaitMs(requestedSeconds: Int): Long =
        minOf(requestedSeconds.coerceAtLeast(1) * 1000L, turnMs()).coerceAtLeast(1_000L)

    /** Clamp a tool-envelope floor to the turn budget. */
    fun toolEnvelopeMs(requestedMs: Long): Long =
        minOf(requestedMs, turnMs()).coerceAtLeast(1_000L)
}
