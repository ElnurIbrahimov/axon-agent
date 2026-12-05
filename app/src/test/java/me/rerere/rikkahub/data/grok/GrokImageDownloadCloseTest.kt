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
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A generated-image download that fails (an HTTP error, a declared size over the cap) closes its response. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class GrokImageDownloadCloseTest {

    private class MemoryStore(var state: GrokAccountState) : GrokStateStore {
        override fun read() = state
        override fun write(state: GrokAccountState) {
            this.state = state
        }
    }

    private val json = Json { ignoreUnknownKeys = true }

    /** Runs one image generation whose result URL answers [code] with a body of declared [length]; true when that body was closed. */
    private fun downloadClosesBody(code: Int, length: Long): Boolean = runBlocking {
        var closed = false
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val builder = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("x")
            if (request.url.encodedPath.endsWith("/images/generations")) {
                builder.body("""{"data":[{"url":"https://imgen.example/a.png"}]}""".toResponseBody("application/json".toMediaType()))
                    .build()
            } else {
                val source = object : ForwardingSource(Buffer().writeUtf8("not an image")) {
                    override fun close() {
                        closed = true
                        super.close()
                    }
                }
                builder.code(code).body(source.buffer().asResponseBody("image/png".toMediaType(), length)).build()
            }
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
        val failure = runCatching {
            GrokProvider(client, repository, json).generateImage(
                ProviderSetting.Grok(),
                ImageGenerationParams(model = Model(modelId = "grok-imagine-image"), prompt = "p"),
            ).toList()
        }.exceptionOrNull()
        assertTrue("the download must fail, got $failure", failure != null)
        closed
    }

    @Test
    fun `a refused download closes its response`() {
        assertTrue(downloadClosesBody(code = 404, length = 12))
    }

    @Test
    fun `a download that declares more than the cap closes its response`() {
        assertTrue(downloadClosesBody(code = 200, length = 64L * 1024 * 1024))
    }
}
