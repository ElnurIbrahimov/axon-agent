package me.rerere.rikkahub.service.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * audit-2026-10-23 3.7 - percentage-based auto-compaction used to return a null trigger whenever
 * the context window was unknown, and null means "do not compact". So the one case where the
 * safeguard matters most - a model nobody has metadata for - was the case where it switched
 * itself off: the turn grew unchecked until the provider rejected it, with no compaction attempt
 * and no message to the user.
 *
 * The trigger now falls back to an assumed 32K window: the planner's 8K floor put the trigger at
 * 6,553 tokens, under Axon's own prompt and tool schemas, so a model with no known window (a custom
 * or local one) compacted at the start of every turn.
 */
class CompactionTriggerTest {

    @Test
    fun `an unknown window falls back to an assumed 32K window instead of disabling`() {
        // 80% of 32,768 = 26,214
        assertEquals(26_214, compactionTriggerFromWindow(windowTokens = null, percent = 80))
    }

    @Test
    fun `a zero or negative window is treated as unknown`() {
        assertEquals(26_214, compactionTriggerFromWindow(windowTokens = 0, percent = 80))
        assertEquals(26_214, compactionTriggerFromWindow(windowTokens = -1, percent = 80))
    }

    @Test
    fun `a known window is used as-is`() {
        assertEquals(102_400, compactionTriggerFromWindow(windowTokens = 128_000, percent = 80))
    }

    @Test
    fun `the percent is clamped to a sane band`() {
        // Below 5 -> 5%; above 95 -> 95%
        assertEquals(409, compactionTriggerFromWindow(windowTokens = 8_192, percent = 0))
        assertEquals(7_782, compactionTriggerFromWindow(windowTokens = 8_192, percent = 100))
    }

    @Test
    fun `the trigger is never zero`() {
        assertTrue(compactionTriggerFromWindow(windowTokens = 1, percent = 5) >= 1)
    }

    @Test
    fun `a huge window compacts by 150K tokens at the latest`() {
        // F7: 80% of a 1M-token window was 800K tokens of context before anything was summarised.
        assertEquals(150_000, compactionTriggerFromWindow(windowTokens = 1_000_000, percent = 80))
        assertEquals(150_000, compactionTriggerFromWindow(windowTokens = 200_000, percent = 80))
        assertEquals(102_400, compactionTriggerFromWindow(windowTokens = 128_000, percent = 80))
    }
}
