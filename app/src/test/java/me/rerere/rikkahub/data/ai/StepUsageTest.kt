package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.merge
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/** Each step of a turn counts only its own usage; nothing is carried into the next step. */
class StepUsageTest {

    private val reply = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(UIMessagePart.Text("step one")),
        usage = TokenUsage(promptTokens = 1_000, completionTokens = 2_500, reasoningTokens = 2_000, cachedTokens = 800),
    )

    @Test
    fun `the reply's usage is cleared before the next step`() {
        val cleared = listOf(UIMessage(role = MessageRole.USER, parts = emptyList()), reply).withStepUsageCleared()
        assertNull(cleared.last().usage)
        assertEquals(reply.parts, cleared.last().parts)
    }

    @Test
    fun `a turn ending in the user's message is left alone`() {
        val messages = listOf(UIMessage(role = MessageRole.USER, parts = emptyList()))
        assertSame(messages, messages.withStepUsageCleared())
    }

    @Test
    fun `a step that does no thinking adds no thinking tokens`() {
        val stepOne = reply.usage
        // Step two reports only prompt/completion; it starts from a cleared reply.
        val stepTwo = (null as TokenUsage?).merge(TokenUsage(promptTokens = 1_200, completionTokens = 100))
        val total = accumulateStepUsage(accumulateStepUsage(null, stepOne), stepTwo)!!
        assertEquals(2_000, total.reasoningTokens)
        assertEquals(800, total.cachedTokens)
    }
}
