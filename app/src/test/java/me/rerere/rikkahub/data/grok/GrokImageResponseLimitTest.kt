package me.rerere.rikkahub.data.grok

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** X2: a Grok Imagine reply holding large base64 images was cut at the 8 MB chat limit and failed to parse. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class GrokImageResponseLimitTest {

    private class MemoryStore(var state: GrokAccountState) : GrokStateStore {
        override fun read() = state
        override fun write(state: GrokAccountState) {
            this.state = state
        }
    }

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `two large images in one reply both come back`() = runBlocking {
        val image = "A".repeat(6 * 1024 * 1024)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{"data":[{"b64_json":"$image"},{"b64_json":"$image"}]}""".toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
        val repository = GrokAccountRepository(
            MemoryStore(
                GrokAccountState(
                    accounts = listOf(
                        GrokAccount(
                            id = "acc", name = "A", accessToken = "t", refreshToken = "r",
                            expiresAt = Long.MAX_VALUE, tokenStatus = GrokTokenStatus.AVAILABLE,
                        ),
                    ),
                ),
            ),
            client,
            json,
        )
        val items = GrokProvider(client, repository, json).generateImage(
            ProviderSetting.Grok(),
            ImageGenerationParams(model = Model(modelId = "grok-imagine-image"), prompt = "p", numOfImages = 2),
        ).toList()
        assertEquals(listOf(image.length, image.length), items.map { it.data.length })
    }
}
