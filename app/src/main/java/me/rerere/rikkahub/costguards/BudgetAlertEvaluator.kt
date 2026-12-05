package me.rerere.rikkahub.costguards

/**
 * Decides when a conversation's token usage warrants a user notification. Pure so it can be
 * tested without Android: the caller owns persistence ([BudgetAlertStateStore]) and delivery.
 *
 * Rules:
 * - No budget configured, or usage dropped back under the soft cap: [Decision.RESET] (forget
 *   the previous announcement so the next crossing re-announces).
 * - Alerts disabled: never announce.
 * - Under the soft cap: nothing.
 * - Soft cap crossed for the first time: announce once ([Decision.ANNOUNCE_WARN]).
 * - Hard cap crossed: announce once ([Decision.ANNOUNCE_HARD]); raising the caps later does
 *   not re-fire the soft warning unless usage first falls under the soft cap again.
 */
object BudgetAlertEvaluator {

    enum class Decision {
        /** Usage is under every cap (or none is set): clear stored state. */
        RESET,

        /** Nothing to do. */
        NONE,

        /** Announce the soft-cap crossing. */
        ANNOUNCE_WARN,

        /** Announce the hard-cap crossing. */
        ANNOUNCE_HARD,
    }

    fun evaluate(
        current: TokenBudgetTracker.BudgetStatus,
        lastAnnounced: TokenBudgetTracker.BudgetStatus?,
        alertsEnabled: Boolean,
    ): Decision {
        if (current == TokenBudgetTracker.BudgetStatus.NO_BUDGET ||
            current == TokenBudgetTracker.BudgetStatus.UNDER_SOFT
        ) {
            return Decision.RESET
        }
        if (!alertsEnabled) return Decision.NONE
        return when {
            current == TokenBudgetTracker.BudgetStatus.OVER_HARD &&
                lastAnnounced != TokenBudgetTracker.BudgetStatus.OVER_HARD -> Decision.ANNOUNCE_HARD

            current == TokenBudgetTracker.BudgetStatus.WARN &&
                (lastAnnounced == null || lastAnnounced == TokenBudgetTracker.BudgetStatus.UNDER_SOFT) ->
                Decision.ANNOUNCE_WARN

            else -> Decision.NONE
        }
    }
}
