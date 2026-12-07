package me.rerere.ai.provider.providers.google

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.stream.PromptBlockedException
import me.rerere.ai.ui.UIMessage
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Google reports a refused prompt as `promptFeedback.blockReason`. On the stream it must end the
 * reply with the typed [PromptBlockedException], not as a bare completion with an empty reply, no
 * error card and no cross-provider failover; the non-stream path must classify it the same way,
 * or the retry loop replays a status-less error that failover cannot read.
 */
class GoogleProviderPromptBlockOrderTest {

    private val setting = ProviderSetting.Google(apiKey = "g-key", baseUrl = "https://gemini.example/v1beta")

    private val params = TextGenerationParams(model = Model(modelId = "gemini-2.5-flash"))

    private val messages = listOf(UIMessage.user("Hello, Dana here"))

    private fun provider(contentType: String, body: String) = GoogleProvider(
        OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody(contentType.toMediaType())).build()
        }.build(),
    )

    private fun failureOf(block: suspend () -> Unit): Throwable? = runBlocking {
        try {
            withTimeout(5_000) { block() }
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            e
        }
    }

    @Test
    fun `a blocked prompt ends the stream with the typed block`() {
        val provider = provider("text/event-stream", "data: {\"promptFeedback\":{\"blockReason\":\"SAFETY\"}}\n\n")

        val failure = failureOf { provider.streamText(setting, messages, params).toList() }

        assertTrue("got $failure", failure is PromptBlockedException)
        assertEquals("SAFETY", (failure as PromptBlockedException).reason)
    }

    @Test
    fun `the non-stream path classifies promptFeedback blocks`() {
        val provider = provider("application/json", """{"promptFeedback":{"blockReason":"PROHIBITED_CONTENT"}}""")

        val failure = failureOf { provider.generateText(setting, messages, params) }

        assertTrue("got $failure", failure is PromptBlockedException)
        assertEquals("PROHIBITED_CONTENT", (failure as PromptBlockedException).reason)
    }
}
