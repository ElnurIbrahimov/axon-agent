package me.rerere.ai.provider.providers.openai

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Large image results were cut at the 8 MiB chat limit and failed to parse, after the images were billed. */
class OpenAIImageResponseLimitTest {

    private fun provider(body: String) = OpenAIProvider(
        OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build(),
    )

    private val setting = ProviderSetting.OpenAI(apiKey = "sk-test", baseUrl = "https://images.example/v1")

    @Test
    fun `two large images in one response both come back`() = runBlocking {
        val image = "A".repeat(6 * 1024 * 1024)
        val body = """{"data":[{"b64_json":"$image"},{"b64_json":"$image"}]}"""

        val items = provider(body).generateImage(setting, ImageGenerationParams(model = Model(modelId = "gpt-image-1"), prompt = "p", numOfImages = 2)).toList()

        assertEquals(2, items.size)
    }

    @Test
    fun `a response past the limit says it is too large`() = runBlocking {
        val body = """{"data":[{"b64_json":"${"A".repeat(30 * 1024 * 1024)}"}]}"""

        val error = runCatching {
            provider(body).generateImage(setting, ImageGenerationParams(model = Model(modelId = "gpt-image-1"), prompt = "p")).toList()
        }.exceptionOrNull()

        assertTrue("got $error", error?.message.orEmpty().contains("too large"))
    }
}
