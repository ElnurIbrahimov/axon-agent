package me.rerere.rikkahub.data.ai.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What a turn on a model on the phone may send, from its measured speed and its context. */
class LocalPromptBudgetTest {

    @Test
    fun `without a sample a CPU reads at the cautious default`() {
        val budget = LocalPromptBudget.of(contextTokens = 16_384, sample = null, onGpu = false)

        assertFalse(budget.measured)
        assertEquals(LocalPromptBudget.CPU_DEFAULT, budget.speed)
        // 15 s less the 1.5 s fixed cost, at 40 tokens a second.
        assertEquals(540, budget.warmTokens)
        // A minute less the fixed cost at 40 tokens a second, under half of the 70% of 16K the prompt may hold (5,734).
        assertEquals(2_340, budget.coldPrefixTokens)
        assertEquals(2_340 * 4 / 2, budget.toolChars)
        assertEquals(2_340 * 4 * 30 / 100, budget.contextBlockChars)
    }

    @Test
    fun `without a sample a GPU reads faster, and the context caps the cold prefix`() {
        val budget = LocalPromptBudget.of(contextTokens = 16_384, sample = null, onGpu = true)

        assertEquals(LocalPromptBudget.GPU_DEFAULT, budget.speed)
        assertEquals(2_025, budget.warmTokens)
        // 58.5 s at 150 tokens a second would be 8,775: half of the 70% the prompt may hold (5,734) caps it.
        assertEquals(16_384 * 35 / 100, budget.coldPrefixTokens)
    }

    @Test
    fun `a measured speed replaces the default`() {
        val measured = PromptSpeed(prefillTokensPerSecond = 100.0, fixedCostMs = 3_000)
        val budget = LocalPromptBudget.of(contextTokens = 32_768, sample = measured, onGpu = false)

        assertTrue(budget.measured)
        assertEquals(measured, budget.speed)
        assertEquals(1_200, budget.warmTokens)
        assertEquals(5_700, budget.coldPrefixTokens)
        assertEquals("a warm turn's own tokens start within 15 s", 15_000L, budget.firstWordMs(1_200))
    }

    @Test
    fun `the prefix takes at most half of what the provider lets the whole prompt hold`() {
        val measured = PromptSpeed(prefillTokensPerSecond = 60.0, fixedCostMs = 1_500)
        // llama.cpp at 8K: the input half of the context less 750 tokens of headroom.
        val llamaCpp = LocalPromptBudget.of(contextTokens = 8_192, sample = measured, onGpu = false, inputTokens = 3_346)
        val unsaid = LocalPromptBudget.of(contextTokens = 8_192, sample = measured, onGpu = false)

        // A minute at 60 tokens a second would be 3,510: half of the 3,346 the prompt may hold caps it.
        assertEquals(1_673, llamaCpp.coldPrefixTokens)
        assertEquals(1_673 * 4 / 2, llamaCpp.toolChars)
        assertEquals(1_673 * 4 * 30 / 100, llamaCpp.contextBlockChars)
        // Unsaid, the whole prompt may hold 70% of the context, and the prefix half of that.
        assertEquals(8_192 * 70 / 100 / 2, unsaid.coldPrefixTokens)
    }

    @Test
    fun `the warm target is about fifteen seconds to the first word`() {
        val budget = LocalPromptBudget.of(contextTokens = 8_192, sample = null, onGpu = false)

        assertEquals(LocalPromptBudget.WARM_TARGET_MS, budget.firstWordMs(budget.warmTokens))
        assertTrue("a cold prefix takes longer", budget.firstWordMs(budget.coldPrefixTokens) > LocalPromptBudget.WARM_TARGET_MS)
        assertTrue(budget.firstWordMs(budget.coldPrefixTokens) <= LocalPromptBudget.COLD_TARGET_MS)
    }

    @Test
    fun `an unusable sample falls back to the processor's default`() {
        listOf(
            PromptSpeed(prefillTokensPerSecond = 0.0, fixedCostMs = 500),
            PromptSpeed(prefillTokensPerSecond = Double.NaN, fixedCostMs = 500),
            PromptSpeed(prefillTokensPerSecond = -5.0, fixedCostMs = 500),
        ).forEach { broken ->
            val budget = LocalPromptBudget.of(contextTokens = 8_192, sample = broken, onGpu = true)
            assertFalse("$broken", budget.measured)
            assertEquals(LocalPromptBudget.GPU_DEFAULT, budget.speed)
        }
    }

    @Test
    fun `an unknown context assumes the smallest local one`() {
        val unknown = LocalPromptBudget.of(contextTokens = null, sample = null, onGpu = false)
        val zero = LocalPromptBudget.of(contextTokens = 0, sample = null, onGpu = false)

        assertEquals(LocalPromptBudget.ASSUMED_CONTEXT_TOKENS, unknown.contextTokens)
        assertEquals(LocalPromptBudget.ASSUMED_CONTEXT_TOKENS, zero.contextTokens)
        assertEquals(4_096 * 35 / 100, unknown.coldPrefixTokens)
    }

    @Test
    fun `the system text and the tools always kept come out of the prefix, and the block gives way first`() {
        // llama.cpp at 8K on a CPU without a sample: 1,673 tokens of cold prefix, 6,692 characters.
        val budget = LocalPromptBudget.of(contextTokens = 8_192, sample = null, onGpu = false, inputTokens = 3_346)

        // A short system prompt: the other tools get the rest of their share, the block all of its own.
        assertEquals(3_346 - 1_200, budget.otherToolChars(systemChars = 1_000, reservedToolChars = 1_200))
        assertEquals(2_007, budget.blockChars(systemChars = 1_000, shownToolChars = 3_346))
        // A longer one: the block gets what is left.
        assertEquals(6_692 - 2_000 - 3_346, budget.blockChars(systemChars = 2_000, shownToolChars = 3_346))
        // A long one: the other tools get what the prefix still has, and the block nothing.
        assertEquals(6_692 - 5_000 - 1_200, budget.otherToolChars(systemChars = 5_000, reservedToolChars = 1_200))
        assertEquals(0, budget.blockChars(systemChars = 5_000, shownToolChars = 1_692))
        // Tools always kept past the tools' share leave nothing for the rest.
        assertEquals(0, budget.otherToolChars(systemChars = 1_000, reservedToolChars = 5_200))
    }

    @Test
    fun `the recall a newest message carries is what its warm budget leaves, never much`() {
        val cpu = LocalPromptBudget.of(contextTokens = 16_384, sample = null, onGpu = false)

        // 540 warm tokens are 2,160 characters: a short message leaves more than the cap.
        assertEquals(LocalPromptBudget.RECALL_MAX_CHARS, cpu.recallChars(messageChars = 100))
        assertEquals(2_160 - 1_500, cpu.recallChars(messageChars = 1_500))
        assertEquals("a long message leaves none", 0, cpu.recallChars(messageChars = 5_000))
    }

    @Test
    fun `the first word of a follow-up and of a new chat come from the measured speed`() {
        // 50 tokens a second and 2 s before the first: a message with the most memories that ride
        // it (300 tokens) takes 6 s more; a new chat also reads its prefix, a minute's worth here.
        val budget = LocalPromptBudget.of(contextTokens = 16_384, sample = PromptSpeed(50.0, 2_000), onGpu = false, inputTokens = 13_000)
        assertEquals(8_000L, budget.followUpFirstWordMs)
        assertEquals(2_900, budget.coldPrefixTokens)
        assertEquals(2_000L + (2_900 + 300) * 1_000 / 50, budget.newChatFirstWordMs)

        // Fast enough that the prompt's room caps the prefix, not the minute.
        val fast = LocalPromptBudget.of(contextTokens = 4_096, sample = PromptSpeed(400.0, 1_000), onGpu = false, inputTokens = 2_000)
        assertEquals(1_000, fast.coldPrefixTokens)
        assertEquals(1_000L + (1_000 + 300) * 1_000 / 400, fast.newChatFirstWordMs)
    }
}
