package me.rerere.rikkahub.data.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * audit-2026-10-23 4.2 - `memoryBudgetFor(null)` returned the flat DEFAULT (8,000 chars) and skipped
 * the reserve subtraction entirely, so a 4K local model got the same memory section as a 200K cloud
 * model: roughly 9.4K chars of memory alone, more than its whole window.
 *
 * An unknown window now assumes the same conservative floor the compaction planner uses and runs
 * the identical arithmetic.
 */
class MemoryWindowFitNullTest {

    @Test
    fun `an unknown window is budgeted conservatively, not at the flat maximum`() {
        val budget = memoryBudgetFor(null)
        assertTrue(
            "an unknown window must not get the full 8,000-char section (was ${budget.maxChars})",
            budget.maxChars < MEMORY_PROMPT_MAX_CHARS,
        )
        // 20% of 8,192 tokens * 4 chars = 6,553, minus the previous-reserve.
        assertEquals(
            6_553 - MemoryBudget.PREVIOUS_RESERVE_CHARS,
            budget.maxChars,
        )
    }

    @Test
    fun `a zero or negative window is treated as unknown`() {
        assertEquals(memoryBudgetFor(null).maxChars, memoryBudgetFor(0).maxChars)
        assertEquals(memoryBudgetFor(null).maxChars, memoryBudgetFor(-1).maxChars)
    }

    @Test
    fun `the same window now budgets the same whether known or assumed`() {
        // The assumed floor is a real window value, so 8,192 must produce exactly the same budget.
        assertEquals(memoryBudgetFor(8_192).maxChars, memoryBudgetFor(null).maxChars)
    }

    @Test
    fun `a large window still caps at the historical maximum`() {
        // The 8,000 cap applies to the raw 20% figure; the previous-entry reserve is then
        // subtracted from the row budget, so the effective ceiling is 8,000 minus the reserve.
        assertEquals(
            MEMORY_PROMPT_MAX_CHARS - MemoryBudget.PREVIOUS_RESERVE_CHARS,
            memoryBudgetFor(200_000).maxChars,
        )
    }

    @Test
    fun `a tiny window is floored but never zero`() {
        assertTrue(memoryBudgetFor(1_000).maxChars >= MemoryBudget.MIN_CHARS)
    }

    @Test
    fun `the reserve is subtracted from the row budget`() {
        val budget = memoryBudgetFor(4_096)
        // 20% of 4,096 * 4 = 3,276; minus the reserve.
        assertEquals(3_276 - MemoryBudget.PREVIOUS_RESERVE_CHARS, budget.maxChars)
    }

    @Test
    fun `pinned rows stay within the row budget`() {
        val budget = memoryBudgetFor(null)
        assertTrue(budget.pinnedMaxChars <= budget.maxChars)
    }
}
