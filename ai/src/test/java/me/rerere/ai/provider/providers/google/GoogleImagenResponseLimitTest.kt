package me.rerere.ai.provider.providers.google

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

/** Imagen results were read at the 8 MiB chat limit, so several large images were cut and failed to parse. */
class GoogleImagenResponseLimitTest {

    private fun provider(body: String) = GoogleProvider(
        OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build(),
    )

    private val setting = ProviderSetting.Google(apiKey = "test-key")

    @Test
    fun `two large images in one response both come back`() = runBlocking {
        val image = "A".repeat(6 * 1024 * 1024)
        val body = """{"predictions":[{"bytesBase64Encoded":"$image"},{"bytesBase64Encoded":"$image"}]}"""

        val items = provider(body).generateImage(
            setting,
            ImageGenerationParams(model = Model(modelId = "imagen-4.0-generate-001"), prompt = "p", numOfImages = 2),
        ).toList()

        assertEquals(2, items.size)
    }

    @Test
    fun `a response past the limit says it is too large`() = runBlocking {
        val body = """{"predictions":[{"bytesBase64Encoded":"${"A".repeat(30 * 1024 * 1024)}"}]}"""

        val error = runCatching {
            provider(body).generateImage(
                setting,
                ImageGenerationParams(model = Model(modelId = "imagen-4.0-generate-001"), prompt = "p"),
            ).toList()
        }.exceptionOrNull()

        assertTrue("got $error", error?.message.orEmpty().contains("too large"))
    }
}
