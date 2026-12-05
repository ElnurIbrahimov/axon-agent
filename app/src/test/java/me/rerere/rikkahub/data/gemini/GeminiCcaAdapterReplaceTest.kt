package me.rerere.rikkahub.data.gemini

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.MessageChunk
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageChoice
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * deep-20 C39c - the CCA transport re-sends cumulative tool args; the adapter now applies
 * the C12 replace heuristic (a complete JSON OBJECT payload replaces accumulated args),
 * with the C36 refinement (scalars parse standalone and must NOT replace).
 */
class GeminiCcaAdapterReplaceTest {

    private fun toolChunk(input: String): MessageChunk = MessageChunk(
        id = "chunk-1",
        model = "gemini-fixture",
        choices = listOf(
            UIMessageChoice(
                index = 0,
                delta = UIMessage(
                    role = MessageRole.ASSISTANT,
                    parts = listOf(
                        UIMessagePart.Tool(toolCallId = "call_1", toolName = "web_search", input = input),
                    ),
                ),
                message = null,
                finishReason = null,
            ),
        ),
    )

    @Test
    fun `a complete cumulative object replaces prior args`() {
        val adapter = GeminiStreamChunkAdapter()
        adapter.translate(toolChunk("{\"q\":\"ka"))
        val second = adapter.translate(toolChunk("{\"q\":\"kafka\"}"))
        val delta = second.filterIsInstance<StreamChunk.ToolCallDelta>().single()
        assertTrue("second cumulative object must replace", delta.replace)
    }

    @Test
    fun `the same complete object sent twice stays one valid object`() {
        val adapter = GeminiStreamChunkAdapter()
        adapter.translate(toolChunk("{\"q\":\"kafka\"}"))
        val second = adapter.translate(toolChunk("{\"q\":\"kafka\"}"))
        assertTrue("an identical re-send must replace, not append", second.filterIsInstance<StreamChunk.ToolCallDelta>().single().replace)
    }

    @Test
    fun `fragments and scalars append instead of replacing`() {
        val adapter = GeminiStreamChunkAdapter()
        adapter.translate(toolChunk("{\"q\":\"202"))
        val scalar = adapter.translate(toolChunk("5"))
        assertFalse("a scalar must not replace", scalar.filterIsInstance<StreamChunk.ToolCallDelta>().single().replace)
        val tail = adapter.translate(toolChunk("\"}"))
        assertFalse("an incomplete tail must not replace", tail.filterIsInstance<StreamChunk.ToolCallDelta>().single().replace)
    }
}
