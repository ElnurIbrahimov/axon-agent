package me.rerere.ai.provider.providers.openai

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * xAI rejects the OpenAI `size` parameter, so image requests to xAI leave it off. The check
 * used to be a substring test on the address, which also dropped `size` for any other
 * service whose address merely contains "x.ai".
 */
class GrokImageSizeHostTest {

    private val bodies = mutableListOf<String>()

    private val provider = OpenAIProvider(
        OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            bodies += Buffer().also { request.body?.writeTo(it) }.readUtf8()
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{"data":[{"b64_json":"QUJD"}]}""".toResponseBody("application/json".toMediaType())).build()
        }.build(),
    )

    private fun sentBody(baseUrl: String, modelId: String = "gpt-image-1"): JsonObject {
        runBlocking {
            provider.generateImage(
                ProviderSetting.OpenAI(apiKey = "sk-test", baseUrl = baseUrl),
                ImageGenerationParams(model = Model(modelId = modelId), prompt = "a lighthouse for Leonie"),
            ).toList()
        }
        return Json.parseToJsonElement(bodies.last()).jsonObject
    }

    @Test
    fun `an address that merely contains x dot ai keeps the size`() {
        assertTrue(sentBody("https://api.sandbox.ai.example/v1").containsKey("size"))
    }

    @Test
    fun `the xAI host drops the size`() {
        assertFalse(sentBody("https://api.x.ai/v1").containsKey("size"))
    }

    @Test
    fun `an ordinary OpenAI-compatible host keeps the size`() {
        assertTrue(sentBody("https://images.example/v1").containsKey("size"))
    }

    @Test
    fun `a grok model drops the size on any host`() {
        assertFalse(sentBody("https://gateway.example/v1", modelId = "grok-2-image").containsKey("size"))
    }
}
