package me.rerere.rikkahub.data.gemini

import java.io.IOException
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
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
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

    /** The host's answer: [sse], then a clean close, or the connection breaking with [breaksWith]. */
    private fun run(sse: String, breaksWith: IOException? = null): Result<List<StreamChunk>> = run { sse to breaksWith }

    /** The same, by the number of the request (from 0): a failed one goes on to the next endpoint. */
    private fun run(answer: (Int) -> Pair<String, IOException?>): Result<List<StreamChunk>> = runBlocking {
        var asked = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val (sse, breaksWith) = answer(asked++)
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(if (breaksWith == null) sse.toResponseBody("text/event-stream".toMediaType()) else broken(sse, breaksWith))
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

    private fun broken(sse: String, failure: IOException) = object : ResponseBody() {
        private val source = object : ForwardingSource(Buffer().writeUtf8(sse)) {
            override fun read(sink: Buffer, byteCount: Long): Long =
                super.read(sink, byteCount).also { if (it == -1L) throw failure }
        }.buffer()
        override fun contentType() = "text/event-stream".toMediaType()
        override fun contentLength() = -1L
        override fun source() = source
    }

    @Test
    fun `a connection that breaks undoes a cut reply only, not one the model had finished`() {
        val reset = IOException("connection reset")
        val whole = run(event("Hello") + event(" world", finish = true), breaksWith = reset).getOrThrow()
        assertEquals("Hello world", whole.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text })
        val error = run(event("Hello"), breaksWith = reset).exceptionOrNull()
        assertTrue("got $error", generateSequence(error) { it.cause }.any { it.message.orEmpty().contains("connection reset") })
    }

    @Test
    fun `an earlier attempt that said done and nothing else does not finish the next one`() {
        val done = """data: {"response":{"candidates":[{"finishReason":"STOP"}]}}""" + "\n\n"
        val error = run { n -> if (n == 0) done to null else "" to IOException("connection reset") }.exceptionOrNull()
        assertTrue("got $error", generateSequence(error) { it.cause }.any { it.message.orEmpty().contains("connection reset") })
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
