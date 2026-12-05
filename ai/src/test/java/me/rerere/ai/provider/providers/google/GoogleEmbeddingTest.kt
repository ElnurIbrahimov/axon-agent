package me.rerere.ai.provider.providers.google

import kotlinx.coroutines.runBlocking
import me.rerere.ai.provider.EmbeddingGenerationParams
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Memory recall by meaning only worked through OpenAI-type providers: a Gemini embedding model
 * under the Google provider threw on every call and recall quietly stayed on keywords.
 */
class GoogleEmbeddingTest {

    private val seen = mutableListOf<Request>()
    private val bodies = mutableListOf<String>()

    private fun provider(body: String) = GoogleProvider(
        OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            seen += request
            bodies += Buffer().also { request.body?.writeTo(it) }.readUtf8()
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build(),
    )

    private val setting = ProviderSetting.Google(apiKey = "test-key", baseUrl = "https://gemini.example/v1beta")

    @Test
    fun `texts are embedded in one batch call and come back in order`() = runBlocking {
        val result = provider("""{"embeddings":[{"values":[0.1,0.2]},{"values":[0.3,0.4]}]}""").generateEmbedding(
            setting,
            EmbeddingGenerationParams(model = Model(modelId = "gemini-embedding-001"), input = listOf("User lives in Baku", "Sebnem")),
        )

        assertEquals(listOf(listOf(0.1f, 0.2f), listOf(0.3f, 0.4f)), result.embeddings)
        val request = seen.single()
        assertEquals("/v1beta/models/gemini-embedding-001:batchEmbedContents", request.url.encodedPath)
        assertEquals("test-key", request.header("x-goog-api-key"))
        val sent = bodies.single()
        assertTrue(sent, sent.contains("\"model\":\"models/gemini-embedding-001\""))
        assertTrue(sent, sent.contains("\"text\":\"Sebnem\""))
    }

    @Test
    fun `a Vertex provider is refused with a plain message`() {
        val error = try {
            runBlocking {
                provider("{}").generateEmbedding(
                    setting.copy(vertexAI = true),
                    EmbeddingGenerationParams(model = Model(modelId = "gemini-embedding-001"), input = listOf("a")),
                )
            }
            null
        } catch (e: IllegalArgumentException) {
            e
        }
        assertTrue("got $error", error?.message.orEmpty().contains("Vertex"))
        assertTrue("nothing was sent", seen.isEmpty())
    }
}
