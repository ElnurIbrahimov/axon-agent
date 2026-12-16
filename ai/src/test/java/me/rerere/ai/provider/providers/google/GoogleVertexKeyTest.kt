package me.rerere.ai.provider.providers.google

import kotlinx.coroutines.runBlocking
import me.rerere.ai.provider.ProviderSetting
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P6: Vertex in API-key mode put the key in the URL (`?key=`), and the stream transport logged the
 * whole response, URL included, so one 403 or 429 left the key in logcat and the bug-report ZIP.
 * The key now goes in the `x-goog-api-key` header, as it does for the Gemini API.
 */
class GoogleVertexKeyTest {

    @Test
    fun `P6, a Vertex key travels in a header, never in the URL`() = runBlocking {
        val seen = mutableListOf<Request>()
        val provider = GoogleProvider(
            OkHttpClient.Builder().addInterceptor { chain ->
                seen += chain.request()
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body("""{"models":[]}""".toResponseBody("application/json".toMediaType())).build()
            }.build(),
        )
        provider.listModels(ProviderSetting.Google(apiKey = "PLACEHOLDER-KEY", vertexAI = true))
        val request = seen.single()
        assertNull(request.url.queryParameter("key"))
        assertFalse(request.url.toString().contains("PLACEHOLDER-KEY"))
        assertEquals("PLACEHOLDER-KEY", request.header("x-goog-api-key"))
    }

    /** P6: a failed stream is logged by its status; the response's own text holds the whole URL. */
    @Test
    fun `P6, a failed stream logs its status, not its URL`() {
        val response = Response.Builder()
            .request(Request.Builder().url("https://aiplatform.googleapis.com/v1/x:streamGenerateContent?alt=sse&key=PLACEHOLDER-KEY").build())
            .protocol(Protocol.HTTP_1_1).code(403).message("Forbidden")
            .body("{}".toResponseBody("application/json".toMediaType()))
            .build()
        val line = me.rerere.ai.provider.stream.sseFailureLogLine(null, response)
        assertFalse(line, line.contains("PLACEHOLDER-KEY"))
        assertFalse(line, line.contains("aiplatform.googleapis.com"))
        assertTrue(line, line.contains("HTTP 403"))
    }
}
