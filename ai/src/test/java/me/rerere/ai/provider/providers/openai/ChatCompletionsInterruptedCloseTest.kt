package me.rerere.ai.provider.providers.openai

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.stream.ProviderInterruptedException
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.KeyRoulette
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A DeepSeek reply that ends with `finish_reason: "aborted"` and a closed socket, with no `[DONE]`,
 * fails in onClosed. That failure used to escape into okhttp's callback, which only logs it, so the
 * flow never closed with it. It must reach the collector as the failure, at once, and not wait for
 * the finish grace, which by then would finish the stream as if it were a clean end.
 */
class ChatCompletionsInterruptedCloseTest {

    private fun closingApi(vararg events: String): ChatCompletionsAPI {
        val body = events.joinToString("") { "data: $it\n\n" }
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody("text/event-stream".toMediaType()))
                .build()
        }.build()
        return ChatCompletionsAPI(client, KeyRoulette.default())
    }

    @Test
    fun `an aborted reply on a closed socket without DONE fails with the interruption`() = runBlocking {
        // The finish grace is left at its real length (5 s); the close must win well before it.
        val api = closingApi(
            """{"id":"r1","choices":[{"index":0,"delta":{"content":"Half a sen"},"finish_reason":"aborted"}]}""",
        )
        val failure = withTimeout(3_000) {
            runCatching {
                api.streamText(
                    providerSetting = ProviderSetting.OpenAI(apiKey = "sk-test", baseUrl = "https://api.deepseek.com"),
                    messages = listOf(UIMessage.user("hi")),
                    params = TextGenerationParams(model = Model(modelId = "deepseek-chat")),
                ).toList()
            }.exceptionOrNull()
        }
        assertTrue("got $failure", failure is ProviderInterruptedException)
    }
}
