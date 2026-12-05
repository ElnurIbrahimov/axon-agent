package me.rerere.rikkahub.data.codex

import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.TextGenerationParams
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The ChatGPT-subscription Codex backend answers 400 "Unsupported parameter" to temperature,
 * top_p and max_output_tokens, which titles, research and translation all set.
 */
class CodexRejectedParamsTest {

    @Test
    fun `sampling and the output cap never reach the codex backend`() {
        val params = TextGenerationParams(
            model = Model(modelId = "gpt-5.5"),
            temperature = 0.2f,
            topP = 0.95f,
            maxTokens = 512,
            reasoningLevel = ReasoningLevel.HIGH,
            sessionId = "conv-1",
        )
        val sent = withoutCodexRejectedParams(params)
        assertNull(sent.temperature)
        assertNull(sent.topP)
        assertNull(sent.maxTokens)
        assertEquals(ReasoningLevel.HIGH, sent.reasoningLevel)
        assertEquals("conv-1", sent.sessionId)
        assertEquals("gpt-5.5", sent.model.modelId)
    }
}
