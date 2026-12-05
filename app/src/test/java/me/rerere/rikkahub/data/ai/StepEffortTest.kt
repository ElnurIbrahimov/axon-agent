package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.ReasoningLevel
import org.junit.Assert.assertEquals
import org.junit.Test

/** The step after the owner speaks thinks fully; tool-reading steps think lightly, where safe. */
class StepEffortTest {

    @Test
    fun `later steps think lightly on per-request hosts`() {
        assertEquals(ReasoningLevel.HIGH, stepReasoningLevel(ReasoningLevel.HIGH, stepIndex = 0, enabled = true, perRequestEffort = true))
        assertEquals(ReasoningLevel.LOW, stepReasoningLevel(ReasoningLevel.HIGH, stepIndex = 3, enabled = true, perRequestEffort = true))
        assertEquals(ReasoningLevel.LOW, stepReasoningLevel(ReasoningLevel.MAX, stepIndex = 1, enabled = true, perRequestEffort = true))
    }

    @Test
    fun `off, auto, low, a switched-off setting and other hosts are left alone`() {
        assertEquals(ReasoningLevel.OFF, stepReasoningLevel(ReasoningLevel.OFF, 2, enabled = true, perRequestEffort = true))
        assertEquals(ReasoningLevel.AUTO, stepReasoningLevel(ReasoningLevel.AUTO, 2, enabled = true, perRequestEffort = true))
        assertEquals(ReasoningLevel.LOW, stepReasoningLevel(ReasoningLevel.LOW, 2, enabled = true, perRequestEffort = true))
        assertEquals(ReasoningLevel.HIGH, stepReasoningLevel(ReasoningLevel.HIGH, 2, enabled = false, perRequestEffort = true))
        // Claude and Gemini: a changed thinking setting can cost the cached prompt.
        assertEquals(ReasoningLevel.HIGH, stepReasoningLevel(ReasoningLevel.HIGH, 2, enabled = true, perRequestEffort = false))
    }

    @Test
    fun `only DeepSeek's own API gets the lighter steps`() {
        org.junit.Assert.assertTrue(stepEffortHostAllowed("https://api.deepseek.com/v1"))
        org.junit.Assert.assertFalse(stepEffortHostAllowed("https://openrouter.ai/api/v1"))
        org.junit.Assert.assertFalse(stepEffortHostAllowed("https://api.openai.com/v1"))
        org.junit.Assert.assertFalse(stepEffortHostAllowed("not a url"))
    }
}
