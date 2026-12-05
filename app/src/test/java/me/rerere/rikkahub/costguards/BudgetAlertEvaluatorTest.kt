package me.rerere.rikkahub.costguards

import me.rerere.rikkahub.costguards.TokenBudgetTracker.BudgetStatus
import org.junit.Assert.assertEquals
import org.junit.Test

class BudgetAlertEvaluatorTest {

    @Test
    fun `first soft crossing announces once`() {
        assertEquals(
            BudgetAlertEvaluator.Decision.ANNOUNCE_WARN,
            BudgetAlertEvaluator.evaluate(BudgetStatus.WARN, null, alertsEnabled = true),
        )
        assertEquals(
            BudgetAlertEvaluator.Decision.NONE,
            BudgetAlertEvaluator.evaluate(BudgetStatus.WARN, BudgetStatus.WARN, alertsEnabled = true),
        )
    }

    @Test
    fun `hard crossing announces after warn and once only`() {
        assertEquals(
            BudgetAlertEvaluator.Decision.ANNOUNCE_HARD,
            BudgetAlertEvaluator.evaluate(BudgetStatus.OVER_HARD, BudgetStatus.WARN, alertsEnabled = true),
        )
        assertEquals(
            BudgetAlertEvaluator.Decision.ANNOUNCE_HARD,
            BudgetAlertEvaluator.evaluate(BudgetStatus.OVER_HARD, null, alertsEnabled = true),
        )
        assertEquals(
            BudgetAlertEvaluator.Decision.NONE,
            BudgetAlertEvaluator.evaluate(BudgetStatus.OVER_HARD, BudgetStatus.OVER_HARD, alertsEnabled = true),
        )
    }

    @Test
    fun `no budget or under soft resets stored state`() {
        assertEquals(
            BudgetAlertEvaluator.Decision.RESET,
            BudgetAlertEvaluator.evaluate(BudgetStatus.NO_BUDGET, BudgetStatus.OVER_HARD, alertsEnabled = true),
        )
        assertEquals(
            BudgetAlertEvaluator.Decision.RESET,
            BudgetAlertEvaluator.evaluate(BudgetStatus.UNDER_SOFT, BudgetStatus.WARN, alertsEnabled = true),
        )
    }

    @Test
    fun `disabled alerts never announce but still reset`() {
        assertEquals(
            BudgetAlertEvaluator.Decision.NONE,
            BudgetAlertEvaluator.evaluate(BudgetStatus.WARN, null, alertsEnabled = false),
        )
        assertEquals(
            BudgetAlertEvaluator.Decision.ANNOUNCE_WARN,
            BudgetAlertEvaluator.evaluate(BudgetStatus.WARN, null, alertsEnabled = true),
        )
    }

    @Test
    fun `dropping from hard to warn does not re-announce`() {
        // Caps raised after a hard-cap alert: usage now sits at WARN; no second warning.
        assertEquals(
            BudgetAlertEvaluator.Decision.NONE,
            BudgetAlertEvaluator.evaluate(BudgetStatus.WARN, BudgetStatus.OVER_HARD, alertsEnabled = true),
        )
    }
}
