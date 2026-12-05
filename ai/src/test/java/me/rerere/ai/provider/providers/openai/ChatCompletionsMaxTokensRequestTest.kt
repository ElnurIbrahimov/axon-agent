package me.rerere.ai.provider.providers.openai

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.KeyRoulette
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * deep-20 C22 (L03) - reasoning hosts reject `max_tokens` with a 400; the request must
 * carry `max_completion_tokens` for the OPENAI_O / GPT-5(.x) / GPT-6 families (mirroring
 * the temperature gate) and keep `max_tokens` for everyone else.
 */
class ChatCompletionsMaxTokensRequestTest {

    private lateinit var api: ChatCompletionsAPI

    @Before
    fun setUp() {
        api = ChatCompletionsAPI(OkHttpClient(), KeyRoulette.default())
    }

    private fun buildRequest(modelId: String, maxTokens: Int?): JsonObject {
        val method = ChatCompletionsAPI::class.java.getDeclaredMethod(
            "buildChatCompletionRequest",
            List::class.java,
            TextGenerationParams::class.java,
            ProviderSetting.OpenAI::class.java,
            Boolean::class.javaPrimitiveType,
        )
        method.isAccessible = true
        val model = Model(modelId = modelId, abilities = listOf(ModelAbility.REASONING))
        val params = TextGenerationParams(model = model, maxTokens = maxTokens)
        val providerSetting = ProviderSetting.OpenAI(baseUrl = "https://api.openai.com/v1")
        return method.invoke(api, listOf(UIMessage.user("hi")), params, providerSetting, true) as JsonObject
    }

    @Test
    fun `reasoning families send max_completion_tokens`() {
        for (id in listOf("o1", "o3-mini", "gpt-5", "gpt-5-mini", "gpt-5.2", "gpt-6-astra")) {
            val body = buildRequest(id, 512)
            assertEquals("max_completion_tokens for $id", "512", body["max_completion_tokens"]?.jsonPrimitive?.content)
            assertNull("no max_tokens for $id", body["max_tokens"])
        }
    }

    @Test
    fun `other models keep max_tokens`() {
        for (id in listOf("deepseek-v3", "kimi-k2.6", "gpt-4o", "qwen-max")) {
            val body = buildRequest(id, 512)
            assertEquals("max_tokens for $id", "512", body["max_tokens"]?.jsonPrimitive?.content)
            assertNull("no max_completion_tokens for $id", body["max_completion_tokens"])
        }
    }

    @Test
    fun `no maxTokens means neither field`() {
        val body = buildRequest("gpt-5.2", null)
        assertNull(body["max_tokens"])
        assertNull(body["max_completion_tokens"])
    }
}
