package me.rerere.rikkahub.ui.components.message

import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The live line's running cost, its steady figures, and how a figure is cut out of its sentence. */
class StreamHealthCostTest {

    private val cheap = Model(modelId = "cheap", pricePromptPerToken = 1e-6, priceCompletionPerToken = 4e-6)

    private fun reply(vararg parts: UIMessagePart, usage: TokenUsage? = null) =
        UIMessage(role = MessageRole.ASSISTANT, parts = parts.toList(), usage = usage)

    @Test
    fun `output tokens are about four characters each, one per CJK character`() {
        assertEquals(0L, estimateOutputTokens(""))
        assertEquals(1L, estimateOutputTokens("abcd"))
        assertEquals(2L, estimateOutputTokens("abcde"))
        assertEquals(3L, estimateOutputTokens("你好吗"))
    }

    @Test
    fun `the running cost prices everything written at the output price`() {
        // 400 + 400 characters of answer and thinking: 200 tokens at $4 per million.
        val cost = liveReplyCostUsd(
            reply(UIMessagePart.Text("a".repeat(400)), UIMessagePart.Reasoning("b".repeat(400))),
            cheap,
        )!!
        assertEquals(200 * 4e-6, cost, 1e-12)
    }

    @Test
    fun `a reported prompt is added, and a provider's own higher figure wins`() {
        val withPrompt = liveReplyCostUsd(
            reply(UIMessagePart.Text("a".repeat(400)), usage = TokenUsage(promptTokens = 1_000)),
            cheap,
        )!!
        assertEquals(1_000 * 1e-6 + 100 * 4e-6, withPrompt, 1e-12)
        val reported = liveReplyCostUsd(
            reply(UIMessagePart.Text("a".repeat(400)), usage = TokenUsage(cost = 0.5)),
            cheap,
        )!!
        assertEquals(0.5, reported, 1e-12)
        // More completion tokens reported than the words show (hidden thinking): the report counts.
        val hidden = liveReplyCostUsd(
            reply(UIMessagePart.Text("ab"), usage = TokenUsage(completionTokens = 1_000)),
            cheap,
        )!!
        assertEquals(1_000 * 4e-6, hidden, 1e-12)
    }

    @Test
    fun `no price, no words or no reply shows no cost`() {
        assertNull(liveReplyCostUsd(reply(UIMessagePart.Text("hello")), Model(modelId = "free")))
        assertNull(liveReplyCostUsd(reply(UIMessagePart.Text("")), cheap))
        assertNull(liveReplyCostUsd(null, cheap))
        assertNull(liveReplyCostUsd(UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("hi"))), cheap))
    }

    @Test
    fun `the cost keeps its decimals so its digits roll`() {
        assertEquals("$0.0031", formatLiveUsd(0.0031))
        assertEquals("$0.4120", formatLiveUsd(0.41204))
        assertEquals("$1.23", formatLiveUsd(1.234))
        assertEquals("<$0.0001", formatLiveUsd(0.00004))
        assertEquals("$0", formatLiveUsd(0.0))
    }

    @Test
    fun `a reading carries the cost of the reply so far`() {
        val meter = StreamHealthMeter().apply { start(0L) }
        val health = readStreamHealth(meter, reply(UIMessagePart.Text("a".repeat(40))), nowMs = 500L, otherModel = null, model = cheap)
        assertEquals(10 * 4e-6, health.costUsd!!, 1e-12)
        assertNull(readStreamHealth(meter, reply(UIMessagePart.Text("a")), nowMs = 1_000L, otherModel = null).costUsd)
    }

    @Test
    fun `a figure is cut out of its sentence in any word order`() {
        assertEquals(
            listOf(HealthSegment("0.9 s", figure = true), HealthSegment(" to first word")),
            figureSegments("${FIGURE_SLOT} to first word", "0.9 s"),
        )
        assertEquals(
            listOf(HealthSegment("首字 "), HealthSegment("0.9 s", figure = true)),
            figureSegments("首字 $FIGURE_SLOT", "0.9 s"),
        )
        assertEquals(listOf(HealthSegment("plain")), figureSegments("plain", "1"))
    }
}
