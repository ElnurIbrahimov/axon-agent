package me.rerere.ai.provider.providers.google

import kotlinx.coroutines.runBlocking
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.HttpException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A non-streaming Gemini call (streaming switched off, titles, background jobs) used to show
 * Google's whole error envelope as raw JSON. It now reads like the streaming path: Google's own
 * message as the text, the status code kept, and the requested wait taken from RetryInfo.
 */
class GoogleGenerateTextErrorTest {

    private fun provider(code: Int, body: String) = GoogleProvider(
        OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("Error")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build(),
    )

    private val setting = ProviderSetting.Google(apiKey = "test-key", baseUrl = "https://gemini.example/v1beta")

    private val params = TextGenerationParams(model = Model(modelId = "gemini-2.5-flash"))

    private fun failureOf(provider: GoogleProvider): HttpException? = try {
        runBlocking { provider.generateText(setting, listOf(UIMessage.user("Hello, Dana here")), params) }
        null
    } catch (e: HttpException) {
        e
    }

    @Test
    fun `a 429 envelope becomes the message Google wrote with its status and wait`() {
        val envelope = """
            {"error":{"code":429,"message":"Resource has been exhausted (e.g. check quota).","status":"RESOURCE_EXHAUSTED",
            "details":[{"@type":"type.googleapis.com/google.rpc.RetryInfo","retryDelay":"17s"}]}}
        """.trimIndent()

        val error = failureOf(provider(429, envelope))

        assertNotNull("a typed HttpException is thrown", error)
        assertEquals(429, error!!.statusCode)
        assertEquals("Resource has been exhausted (e.g. check quota).", error.message)
        assertFalse("no raw JSON in the text", error.message.orEmpty().contains("{"))
        assertEquals(17_000L, error.retryAfterMs)
    }

    @Test
    fun `a malformed function call is a failed step, not an empty answer`() {
        val body = """{"candidates":[{"content":{"role":"model","parts":[]},"finishReason":"MALFORMED_FUNCTION_CALL"}]}"""
        val failure = try {
            runBlocking { provider(200, body).generateText(setting, listOf(UIMessage.user("Hello, Dana here")), params) }
            null
        } catch (e: me.rerere.ai.provider.stream.ProviderInterruptedException) {
            e
        }
        assertNotNull("the step fails with an honest error", failure)
        assertTrue(failure!!.message.orEmpty().contains("MALFORMED_FUNCTION_CALL"))
    }

    @Test
    fun `a non-JSON error page keeps the status`() {
        val error = failureOf(provider(503, "<html><body>Service Unavailable</body></html>"))

        assertNotNull(error)
        assertEquals(503, error!!.statusCode)
        assertTrue(error.message.orEmpty().isNotBlank())
    }
}
