package me.rerere.rikkahub.data.ai.limits

import me.rerere.rikkahub.data.preferences.TermuxDefaults
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Audit 2026-10-18 P0.5.3 - the wall-clock caps are one model, derived from the
 * user-configured turn budget. These tests pin the three rules that used to contradict
 * each other: cron never waits longer than the turn can run, a sub-agent's declared
 * timeout is clamped to the child turn budget, and a tool envelope never outlives the turn.
 */
class TurnBudgetTest {

    private var original: Long = 0

    @Before
    fun saveBudget() {
        original = ToolRuntimeLimits.turnBudgetMs
    }

    @After
    fun restoreBudget() {
        ToolRuntimeLimits.turnBudgetMs = original
    }

    @Test
    fun `cron wait never exceeds the turn budget`() {
        ToolRuntimeLimits.turnBudgetMs = 5L * 60_000L
        assertEquals(5L * 60_000L, TurnBudget.cronLlmWaitMs())

        ToolRuntimeLimits.turnBudgetMs = TermuxDefaults.DEFAULT_TURN_BUDGET_MS // 10 min
        assertEquals(TurnBudget.CRON_WORKER_CEILING_MS, TurnBudget.cronLlmWaitMs())

        ToolRuntimeLimits.turnBudgetMs = 60L * 60_000L // user maximum
        assertEquals(
            "a 60-min budget must still respect the WorkManager ceiling",
            TurnBudget.CRON_WORKER_CEILING_MS,
            TurnBudget.cronLlmWaitMs(),
        )
    }

    @Test
    fun `a cron run promoted to a foreground service waits the whole turn budget`() {
        ToolRuntimeLimits.turnBudgetMs = 20L * 60_000L
        assertEquals("promoted with 20 min gives 20 min", 20L * 60_000L, TurnBudget.cronLlmWaitMs(promoted = true))
        assertEquals("refused: still under the ceiling", TurnBudget.CRON_WORKER_CEILING_MS, TurnBudget.cronLlmWaitMs(promoted = false))
        ToolRuntimeLimits.turnBudgetMs = 5L * 60_000L
        assertEquals("never past the turn itself", 5L * 60_000L, TurnBudget.cronLlmWaitMs(promoted = true))
    }

    @Test
    fun `cron wait has a floor so a tiny budget cannot starve a run`() {
        ToolRuntimeLimits.turnBudgetMs = 1L // pathological
        assertTrue(TurnBudget.cronLlmWaitMs() >= 60_000L)
    }

    @Test
    fun `sub-agent timeout is clamped to the child turn budget`() {
        ToolRuntimeLimits.turnBudgetMs = 10L * 60_000L
        assertEquals(
            "the declared 30-min default cannot outlive a 10-min turn",
            10L * 60_000L,
            TurnBudget.subAgentWaitMs(1800),
        )
        assertEquals(60_000L, TurnBudget.subAgentWaitMs(60))
        assertTrue("a zero/negative timeout degrades to 1s, not zero", TurnBudget.subAgentWaitMs(0) >= 1_000L)
    }

    @Test
    fun `tool envelopes are clamped to the turn budget`() {
        ToolRuntimeLimits.turnBudgetMs = 5L * 60_000L
        assertEquals(5L * 60_000L, TurnBudget.toolEnvelopeMs(15L * 60_000L))
        assertEquals(30_000L, TurnBudget.toolEnvelopeMs(30_000L))
        assertTrue(TurnBudget.toolEnvelopeMs(0L) >= 1_000L)
    }
}
