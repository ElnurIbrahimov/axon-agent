package me.rerere.ai.provider.providers.openai

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.KeyRoulette
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The temperature gate blocked gpt-5 but let dotted ids through (the GPT_5 matcher leaves them out
 * on purpose), so gpt-5.5 / gpt-6 requests carried a temperature the backend refuses.
 */
class DottedGptTemperatureGateTest {

    private fun params(modelId: String) = TextGenerationParams(
        model = Model(modelId = modelId),
        temperature = 0.3f,
        topP = 0.95f,
    )

    private fun responsesBody(modelId: String): JsonObject = ResponseAPI(OkHttpClient()).buildRequestBody(
        ProviderSetting.OpenAI(baseUrl = "https://api.openai.com/v1"),
        listOf(UIMessage.user("hi")),
        params(modelId),
        stream = true,
    )

    private fun chatBody(modelId: String): JsonObject {
        val method = ChatCompletionsAPI::class.java.getDeclaredMethod(
            "buildChatCompletionRequest",
            List::class.java,
            TextGenerationParams::class.java,
            ProviderSetting.OpenAI::class.java,
            Boolean::class.javaPrimitiveType,
        )
        method.isAccessible = true
        return method.invoke(
            ChatCompletionsAPI(OkHttpClient(), KeyRoulette.default()),
            listOf(UIMessage.user("hi")),
            params(modelId),
            ProviderSetting.OpenAI(baseUrl = "https://api.openai.com/v1"),
            true,
        ) as JsonObject
    }

    @Test
    fun `dotted gpt-5 and gpt-6 ids are matched`() {
        for (id in listOf("gpt-5.5", "gpt-5.6-codex", "GPT-5.5", "gpt-6", "gpt-6.2-sol", "openai/gpt-5.5")) {
            assertTrue(id, isDottedGptReasoningModel(id))
        }
        for (id in listOf("gpt-5", "gpt-4.1", "gpt-4o", "deepseek-flash", "chatgpt-4o-latest")) {
            assertFalse(id, isDottedGptReasoningModel(id))
        }
    }

    @Test
    fun `responses requests for dotted ids carry no temperature or top_p`() {
        for (id in listOf("gpt-5.5", "gpt-6.2-sol")) {
            val body = responsesBody(id)
            assertNull("temperature for $id", body["temperature"])
            assertNull("top_p for $id", body["top_p"])
        }
    }

    @Test
    fun `chat completions requests for dotted ids carry no temperature either`() {
        assertNull(chatBody("gpt-5.5")["temperature"])
        assertNull(chatBody("gpt-5.5")["top_p"])
    }

    @Test
    fun `older models keep their temperature`() {
        assertEquals("0.3", responsesBody("gpt-4.1")["temperature"]?.jsonPrimitive?.content)
        assertEquals("0.3", chatBody("gpt-4o")["temperature"]?.jsonPrimitive?.content)
    }
}
