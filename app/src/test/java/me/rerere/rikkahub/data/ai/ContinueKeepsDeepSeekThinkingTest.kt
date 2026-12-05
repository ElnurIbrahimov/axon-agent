package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * DeepSeek with tools answers 400 when an earlier reply comes back without its thinking, so
 * Continue (and the automatic Continue after a dropped stream) keeps it there; elsewhere it goes.
 */
class ContinueKeepsDeepSeekThinkingTest {

    private val question = UIMessage.user("tell me a story")
    private val partial = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(UIMessagePart.Reasoning("let me think"), UIMessagePart.Text("Once upon a ti")),
    )

    @Test
    fun `deepseek's own api keeps the thinking on continue`() {
        assertTrue(keepsThinkingOnContinue(ProviderSetting.OpenAI(baseUrl = "https://api.deepseek.com")))
        assertTrue(keepsThinkingOnContinue(ProviderSetting.OpenAI(baseUrl = "https://api.deepseek.com/v1")))
    }

    @Test
    fun `other hosts drop it as before`() {
        assertFalse(keepsThinkingOnContinue(ProviderSetting.OpenAI(baseUrl = "https://api.openai.com/v1")))
        assertFalse(keepsThinkingOnContinue(ProviderSetting.OpenAI(baseUrl = "https://openrouter.ai/api/v1")))
    }

    @Test
    fun `a kept continuation sends the partial reply's thinking`() {
        val sent = continuationRequest(listOf(question, partial), keepThinking = true)
        val reply = sent.last { it.role == MessageRole.ASSISTANT }
        assertEquals("let me think", reply.parts.filterIsInstance<UIMessagePart.Reasoning>().single().reasoning)
        assertEquals(MessageRole.USER, sent.last().role)
    }

    @Test
    fun `the default continuation still drops it`() {
        val sent = continuationRequest(listOf(question, partial))
        assertTrue(sent.last { it.role == MessageRole.ASSISTANT }.parts.none { it is UIMessagePart.Reasoning })
    }
}
