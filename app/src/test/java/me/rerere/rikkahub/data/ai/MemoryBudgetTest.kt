package me.rerere.rikkahub.data.ai

import me.rerere.rikkahub.data.model.AssistantMemory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-10-22 ten-lens L04-5 - the per-turn memory block is volatile (it rides the last user
 * message, so it is never cache-eligible) and was a flat 8 000 chars regardless of the model. A
 * 4k-context local model received the same section as a 200k cloud model.
 */
class MemoryBudgetTest {

    private fun memory(index: Int, length: Int) =
        AssistantMemory(id = index, content = "fact $index " + "x".repeat(length - 8))

    @Test
    fun `an unknown window is budgeted conservatively, not at the flat maximum`() {
        // audit-2026-10-23 4.2 - an unknown window used to return MemoryBudget.DEFAULT (the flat
        // 8,000) and skip the reserve subtraction entirely, so a 4K local model received the same
        // memory section as a 200K cloud model. It now assumes the conservative 8,192-token floor.
        assertEquals(memoryBudgetFor(8_192), memoryBudgetFor(null))
        assertEquals(memoryBudgetFor(8_192), memoryBudgetFor(0))
        assertTrue(memoryBudgetFor(null).maxChars < MEMORY_PROMPT_MAX_CHARS)
    }

    @Test
    fun `a small window gets a small section`() {
        val small = memoryBudgetFor(4_096)
        // 20% of ~16 384 chars, minus the previous-line reserve, floored at 600.
        assertEquals(3_276 - 1_400, small.maxChars)
        assertTrue("pinned must not exceed the shared budget", small.pinnedMaxChars <= small.maxChars)
    }

    @Test
    fun `a large window is still capped at the historical maximum`() {
        val large = memoryBudgetFor(200_000)
        assertTrue(large.maxChars <= 8_000)
        assertTrue(large.maxChars > memoryBudgetFor(4_096).maxChars)
    }

    @Test
    fun `a tiny window cannot fall below the useful floor`() {
        val tiny = memoryBudgetFor(512)
        assertTrue(tiny.maxChars >= MemoryBudget.MIN_CHARS)
    }

    @Test
    fun `the budget actually shrinks what is injected`() {
        val memories = (1..30).map { memory(it, 900) }
        val small = selectMemories(memories, memoryBudgetFor(4_096))
        val large = selectMemories(memories, memoryBudgetFor(200_000))
        assertTrue("small window must carry fewer rows", small.size < large.size)
        assertTrue("and fewer chars", small.sumOf { it.content.length } < large.sumOf { it.content.length })
    }

    @Test
    fun `pinned rows are bounded by the scaled budget too`() {
        val pinned = (1..10).map { memory(it, 900).copy(pinned = true) }
        val selected = selectMemories(pinned, memoryBudgetFor(4_096))
        val chars = selected.sumOf { it.content.length }
        assertTrue("pinned chars $chars must fit the scaled budget", chars <= memoryBudgetFor(4_096).pinnedMaxChars + 900)
    }
}
