package me.rerere.rikkahub.data.gemini

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.StreamChunk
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
 * The Gemini OAuth stream treated a connection that closed after some text as a finished reply,
 * and an event it could not read (malformed, or over the per-event size limit) was logged and
 * skipped: a cut-off reply or a lost tool call looked like a complete answer.
 */
class GeminiOAuthStreamEndingTest {

    private class MemoryStore(var state: GeminiAccountState) : GeminiStateStore {
        override fun read() = state
        override fun write(state: GeminiAccountState) {
            this.state = state
        }
    }

    private val json = Json { ignoreUnknownKeys = true }

    private fun event(text: String, finish: Boolean = false): String {
        val finishField = if (finish) ""","finishReason":"STOP"""" else ""
        return """data: {"response":{"candidates":[{"content":{"role":"model","parts":[{"text":"$text"}]}$finishField}]}}""" + "\n\n"
    }

    private fun run(sse: String): Result<List<StreamChunk>> = runBlocking {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(sse.toResponseBody("text/event-stream".toMediaType()))
                .build()
        }.build()
        val account = GeminiAccount(
            id = "acc",
            name = "Test",
            projectId = "proj",
            accessToken = "token",
            refreshToken = "refresh",
            expiresAt = Long.MAX_VALUE,
            tokenStatus = GeminiTokenStatus.AVAILABLE,
        )
        val repository = GeminiAccountRepository(MemoryStore(GeminiAccountState(listOf(account))), client, json)
        runCatching {
            GeminiProvider(client, repository, json).streamText(
                ProviderSetting.GeminiOAuth(),
                listOf(UIMessage.user("hi")),
                TextGenerationParams(model = Model(modelId = "gemini-2.5-flash")),
            ).toList()
        }
    }

    @Test
    fun `a reply that ends without a finish reason is an error`() {
        val error = run(event("Hello, the answer is")).exceptionOrNull()
        assertTrue("a cut-off reply must not end as a success: $error", error?.message?.contains("before the model finished") == true)
    }

    @Test
    fun `an event that cannot be read is an error, not skipped`() {
        val error = run(event("Hello") + "data: {not json\n\n" + event(" world", finish = true)).exceptionOrNull()
        assertTrue("a lost event must not end as a success: $error", error?.message?.contains("unreadable stream event") == true)
    }

    @Test
    fun `a reply with a finish reason completes`() {
        val chunks = run(event("Hello") + event(" world", finish = true)).getOrThrow()
        val text = chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text }
        assertEquals("Hello world", text)
    }
}
