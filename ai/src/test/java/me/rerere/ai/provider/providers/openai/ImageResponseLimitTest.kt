package me.rerere.ai.provider.providers.openai

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.rerere.ai.provider.ImageEditParams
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
import java.io.File

/**
 * X2: OpenRouter's image replies (the /images endpoint, the chat-completions image path and the
 * edit through it) were read at the 8 MB chat limit, so one large image was cut and failed to
 * parse after it was paid for. They are read at the per-image limit now, like OpenAI's.
 */
class ImageResponseLimitTest {

    private val image = "A".repeat(12 * 1024 * 1024)

    private fun provider(reply: (path: String) -> Pair<Int, String>) = OpenAIProvider(
        OkHttpClient.Builder().addInterceptor { chain ->
            val (code, body) = reply(chain.request().url.encodedPath)
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("x")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build(),
    )

    private val openRouter = ProviderSetting.OpenAI(apiKey = "sk-test", baseUrl = "https://openrouter.ai/api/v1")
    private val model = Model(modelId = "google/gemini-3-pro-image-preview")
    private val chatReply = """{"choices":[{"message":{"content":"","images":[{"image_url":{"url":"data:image/png;base64,$image"}}]}}]}"""

    @Test
    fun `a large image from the images endpoint comes back whole`() = runBlocking {
        val items = provider { 200 to """{"data":[{"b64_json":"$image"}]}""" }
            .generateImage(openRouter, ImageGenerationParams(model = model, prompt = "p")).toList()
        assertEquals(image.length, items.single().data.length)
    }

    @Test
    fun `a large image from the chat-completions path comes back whole`() = runBlocking {
        val items = provider { path -> if (path.endsWith("/images")) 405 to "" else 200 to chatReply }
            .generateImage(openRouter, ImageGenerationParams(model = model, prompt = "p")).toList()
        assertEquals(image.length, items.single().data.length)
    }

    @Test
    fun `a large edited image comes back whole`() = runBlocking {
        val source = File.createTempFile("source", ".png").apply { writeBytes(byteArrayOf(1, 2, 3)); deleteOnExit() }
        val items = provider { path -> if (path.endsWith("/images")) 405 to "" else 200 to chatReply }
            .editImage(openRouter, ImageEditParams(model = model, prompt = "p", images = listOf(source.absolutePath))).toList()
        assertEquals(image.length, items.single().data.length)
    }

    @Test
    fun `a reply past the per-image limit says it is too large`() = runBlocking {
        val error = runCatching {
            provider { 200 to """{"data":[{"b64_json":"${"A".repeat(30 * 1024 * 1024)}"}]}""" }
                .generateImage(openRouter, ImageGenerationParams(model = model, prompt = "p")).toList()
        }.exceptionOrNull()
        assertTrue("got $error", error?.message.orEmpty().contains("too large"))
    }
}
