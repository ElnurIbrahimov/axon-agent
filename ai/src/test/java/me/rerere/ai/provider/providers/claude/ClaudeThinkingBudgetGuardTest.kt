package me.rerere.ai.provider.providers.claude

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Ten-lens 2026-10-13 (L02-01) - a CLASSIC-dialect Claude host with reasoning enabled and a
 * user max_tokens <= 1024 must produce a valid request (thinking disabled), never throw from
 * an empty coerceIn range. The classic dialect resolves for every non-api.anthropic.com host
 * (MiniMax's /anthropic endpoint, gateways).
 */
class ClaudeThinkingBudgetGuardTest {

    private val provider = ClaudeProvider(OkHttpClient())

    private fun request(maxTokens: Int?, level: ReasoningLevel): JsonObject {
        val method = ClaudeProvider::class.java.getDeclaredMethod(
            "buildMessageRequest",
            ProviderSetting.Claude::class.java,
            List::class.java,
            TextGenerationParams::class.java,
            Boolean::class.javaPrimitiveType,
        )
        method.isAccessible = true
        val setting = ProviderSetting.Claude(baseUrl = "https://api.minimax.io/anthropic/v1")
        val params = TextGenerationParams(
            model = Model(modelId = "claude-x", abilities = listOf(ModelAbility.REASONING)),
            maxTokens = maxTokens,
            reasoningLevel = level,
        )
        val messages = listOf(
            UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("hi"))),
        )
        return method.invoke(provider, setting, messages, params, false) as JsonObject
    }

    @Test
    fun `classic thinking is disabled when max_tokens cannot fit the minimum budget`() {
        val body = request(maxTokens = 1024, level = ReasoningLevel.LOW)
        assertEquals(
            "disabled",
            body["thinking"]!!.jsonObject["type"]!!.jsonPrimitive.content,
        )
        assertEquals(1024, body["max_tokens"]!!.jsonPrimitive.int)
    }

    @Test
    fun `classic thinking stays enabled when the ceiling fits the budget`() {
        val body = request(maxTokens = 2048, level = ReasoningLevel.LOW)
        val thinking = body["thinking"]!!.jsonObject
        assertEquals("enabled", thinking["type"]!!.jsonPrimitive.content)
        assertEquals(1024, thinking["budget_tokens"]!!.jsonPrimitive.int)
    }
}
