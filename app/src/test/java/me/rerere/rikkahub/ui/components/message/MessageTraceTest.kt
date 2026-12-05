package me.rerere.rikkahub.ui.components.message

import kotlinx.datetime.LocalDateTime
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SOTA round C - trace projection contract: cost priority (reported > estimated), token
 * mapping, tool aggregation, annotation mapping, and the pure formatters.
 */
class MessageTraceTest {

    private fun msg(
        usage: TokenUsage? = null,
        parts: List<UIMessagePart> = listOf(UIMessagePart.Text("hi")),
        annotations: List<UIMessageAnnotation> = emptyList(),
        stopReason: String? = null,
        finishedAt: LocalDateTime? = null,
    ) = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = parts,
        annotations = annotations,
        usage = usage,
        stopReason = stopReason,
        finishedAt = finishedAt,
    )

    @Test
    fun `provider reported cost wins over estimate`() {
        val trace = MessageTrace.build(
            message = msg(usage = TokenUsage(promptTokens = 1000, completionTokens = 100, totalTokens = 1100, cost = 0.0012)),
            model = Model(pricePromptPerToken = 9.9, priceCompletionPerToken = 9.9),
            providerLabel = null,
            contextWindow = 100_000,
        )
        assertEquals(0.0012, trace.costUsd!!, 1e-9)
        assertFalse(trace.costIsEstimate)
    }

    @Test
    fun `cost is estimated from prices when provider does not report it`() {
        val trace = MessageTrace.build(
            message = msg(usage = TokenUsage(promptTokens = 1000, completionTokens = 100, cachedTokens = 400, totalTokens = 1100)),
            model = Model(
                pricePromptPerToken = 0.000001,
                priceCachedPromptPerToken = 0.0000005,
                priceCompletionPerToken = 0.000002,
            ),
            providerLabel = "OpenRouter",
            contextWindow = 100_000,
        )
        assertEquals(0.001, trace.costUsd!!, 1e-9)
        assertTrue(trace.costIsEstimate)
    }

    @Test
    fun `no usage means no tokens and no cost`() {
        val trace = MessageTrace.build(msg(), model = null, providerLabel = null, contextWindow = 100_000)
        assertNull(trace.promptTokens)
        assertNull(trace.completionTokens)
        assertNull(trace.costUsd)
        assertNull(trace.contextPercent)
        assertNull(trace.durationMs)
    }

    @Test
    fun `context percent uses prompt tokens over window`() {
        val trace = MessageTrace.build(
            message = msg(usage = TokenUsage(promptTokens = 64_000, completionTokens = 1, totalTokens = 64_001)),
            model = null,
            providerLabel = null,
            contextWindow = 100_000,
        )
        assertEquals(64, trace.contextPercent)
    }

    @Test
    fun `tools aggregate names and denials`() {
        val tools = listOf(
            UIMessagePart.Tool(
                toolCallId = "1",
                toolName = "web_search",
                input = "{}",
                output = listOf(UIMessagePart.Text("done")),
            ),
            UIMessagePart.Tool(
                toolCallId = "2",
                toolName = "web_search",
                input = "{}",
                output = listOf(UIMessagePart.Text("done")),
            ),
            UIMessagePart.Tool(
                toolCallId = "3",
                toolName = "read_url",
                input = "{}",
                approvalState = ToolApprovalState.Denied("nope"),
            ),
        )
        val trace = MessageTrace.build(msg(parts = tools), model = null, providerLabel = null, contextWindow = null)
        assertEquals(3, trace.toolEntries.size)
        assertEquals(1, trace.deniedCount)
        assertEquals("web_search ×2, read_url", MessageTrace.toolSummary(trace.toolEntries))
    }

    @Test
    fun `annotations map to memory plan and reflection`() {
        val trace = MessageTrace.build(
            message = msg(
                annotations = listOf(
                    UIMessageAnnotation.RecalledMemory(ids = listOf(1, 2), count = 2),
                    UIMessageAnnotation.Plan(steps = listOf("a", "b", "c")),
                    UIMessageAnnotation.Reflection(gaveUp = true, note = "unreachable"),
                )
            ),
            model = null,
            providerLabel = null,
            contextWindow = null,
        )
        assertEquals(2, trace.memoryCount)
        assertEquals(3, trace.planSteps)
        assertEquals(true, trace.reflectionGaveUp)
    }

    @Test
    fun `stop reason passes through`() {
        val trace = MessageTrace.build(
            msg(stopReason = "max_steps"),
            model = null,
            providerLabel = null,
            contextWindow = null,
        )
        assertEquals("max_steps", trace.stopReason)
    }

    @Test
    fun `duration computed from created to finished`() {
        val trace = MessageTrace.build(
            msg(finishedAt = LocalDateTime(2026, 1, 1, 10, 0, 12)),
            model = null,
            providerLabel = null,
            contextWindow = null,
        )
        // createdAt defaults to now; finishedAt is in the past -> negative -> null guard.
        assertNull(trace.durationMs)
        val fixedCreated = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("hi")),
            createdAt = LocalDateTime(2026, 1, 1, 10, 0, 0),
            finishedAt = LocalDateTime(2026, 1, 1, 10, 0, 12),
        )
        val fixedTrace = MessageTrace.build(fixedCreated, model = null, providerLabel = null, contextWindow = null)
        assertEquals(12_000L, fixedTrace.durationMs)
    }

    @Test
    fun `format duration`() {
        assertEquals("0.8s", MessageTrace.formatDuration(800))
        assertEquals("12.4s", MessageTrace.formatDuration(12_400))
        assertEquals("2m 03s", MessageTrace.formatDuration(123_000))
    }

    @Test
    fun `format cost`() {
        assertEquals("$0.0031", MessageTrace.formatCost(0.0031))
        assertEquals("$0.120", MessageTrace.formatCost(0.12))
        assertEquals("$2.50", MessageTrace.formatCost(2.5))
    }
}
