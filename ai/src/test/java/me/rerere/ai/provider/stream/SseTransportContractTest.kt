package me.rerere.ai.provider.stream

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.claude.ClaudeProvider
import me.rerere.ai.provider.providers.google.GoogleProvider
import me.rerere.ai.provider.providers.openai.ChatCompletionsAPI
import me.rerere.ai.provider.providers.openai.ResponseAPI
import me.rerere.ai.provider.providers.openai.ResponseStreamFailureException
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.FailedKeyStore
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.KeyRoulette
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The contract every provider stream keeps on the shared SSE transport, driven through each
 * provider's real streamText against a fake host: a whole reply finishes once; a clean close
 * without the completion marker is a cut reply with [StreamClosedBeforeTerminalException] among
 * its causes (the Responses stream too, so failover treats all four alike); a rejected key is
 * parked and its status kept; an empty error body keeps its status and the Retry-After wait; a
 * reply that is not an event stream still shows the server's own message; an undecodable event
 * is skipped (but fails a Responses stream); any other decoder failure ends the stream; a
 * connection that breaks only after the reply was finished does not undo it.
 */
class SseTransportContractTest {

    private enum class Api { CLAUDE, GEMINI, CHAT_COMPLETIONS, RESPONSES }

    private val claude = ProviderSetting.Claude(apiKey = "sk-sam", baseUrl = "https://claude.example/v1")
    private val gemini = ProviderSetting.Google(apiKey = "sk-sam", baseUrl = "https://gemini.example/v1beta")
    private val chat = ProviderSetting.OpenAI(apiKey = "sk-sam", baseUrl = "https://chat.example/v1")
    private val responses = ProviderSetting.OpenAI(
        apiKey = "sk-sam",
        baseUrl = "https://responses.example/v1",
        useResponseApi = true,
    )

    @Before
    fun setUp() = FailedKeyStore.resetForTest()

    @After
    fun tearDown() = FailedKeyStore.resetForTest()

    /** A host that answers every request with [code] and [body]. */
    private class Host(
        code: Int,
        body: String,
        contentType: String = "text/event-stream",
        headers: Map<String, String> = emptyMap(),
        /** When set, the connection breaks with it after [body] instead of closing. */
        breaksWith: IOException? = null,
    ) {
        val client: OkHttpClient = OkHttpClient.Builder().addInterceptor { chain ->
            val response = Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("Fake")
                .body(if (breaksWith == null) body.toResponseBody(contentType.toMediaType()) else broken(body, contentType, breaksWith))
            headers.forEach { (name, value) -> response.header(name, value) }
            response.build()
        }.build()

        private fun broken(body: String, contentType: String, failure: IOException) = object : ResponseBody() {
            private val source = object : ForwardingSource(Buffer().writeUtf8(body)) {
                override fun read(sink: Buffer, byteCount: Long): Long =
                    super.read(sink, byteCount).also { if (it == -1L) throw failure }
            }.buffer()
            override fun contentType() = contentType.toMediaType()
            override fun contentLength() = -1L
            override fun source() = source
        }
    }

    private class Outcome(val chunks: List<StreamChunk>, val failure: Throwable?) {
        val text: String get() = chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text }
        val finishes: Int get() = chunks.count { it is StreamChunk.Finish }
    }

    private fun providerId(api: Api): String = when (api) {
        Api.CLAUDE -> claude.id.toString()
        Api.GEMINI -> gemini.id.toString()
        Api.CHAT_COMPLETIONS -> chat.id.toString()
        Api.RESPONSES -> responses.id.toString()
    }

    private suspend fun streamOf(api: Api, client: OkHttpClient, apiKey: String): Flow<StreamChunk> {
        val messages = listOf(UIMessage.user("Hi, Sam here"))
        return when (api) {
            Api.CLAUDE -> ClaudeProvider(client).streamText(
                claude.copy(apiKey = apiKey), messages, TextGenerationParams(model = Model(modelId = "claude-test")),
            )
            Api.GEMINI -> GoogleProvider(client).streamText(
                gemini.copy(apiKey = apiKey), messages, TextGenerationParams(model = Model(modelId = "gemini-test")),
            )
            Api.CHAT_COMPLETIONS -> ChatCompletionsAPI(client, KeyRoulette.default()).streamText(
                chat.copy(apiKey = apiKey), messages, TextGenerationParams(model = Model(modelId = "gpt-test")),
            )
            Api.RESPONSES -> ResponseAPI(client).streamText(
                responses.copy(apiKey = apiKey), messages, TextGenerationParams(model = Model(modelId = "gpt-test")),
            )
        }
    }

    private fun collectFrom(api: Api, host: Host, apiKey: String = "sk-sam"): Outcome = runBlocking {
        val chunks = mutableListOf<StreamChunk>()
        val failure = try {
            withTimeout(10_000) { streamOf(api, host.client, apiKey).collect { chunks += it } }
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            e
        }
        Outcome(chunks, failure)
    }

    private fun causes(failure: Throwable?): List<Throwable> = generateSequence(failure) { it.cause }.take(8).toList()

    private fun sse(vararg events: String): String = events.joinToString("") { "data: $it\n\n" }

    private fun typed(type: String, data: String): String = "event: $type\ndata: $data\n\n"

    private val claudeStart =
        typed(
            "message_start",
            """{"type":"message_start","message":{"id":"msg_sam","model":"claude-test","usage":{"input_tokens":5,"output_tokens":0}}}""",
        ) + typed("content_block_start", """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""")

    private fun claudeText(text: String): String =
        typed("content_block_delta", """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"$text"}}""")

    private val claudeEnd =
        typed("content_block_stop", """{"type":"content_block_stop","index":0}""") +
            typed("message_delta", """{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":3}}""") +
            typed("message_stop", """{"type":"message_stop"}""")

    private fun geminiText(text: String): String =
        """{"candidates":[{"content":{"role":"model","parts":[{"text":"$text"}]}}]}"""

    private val geminiLast =
        """{"candidates":[{"content":{"role":"model","parts":[{"text":"Sam"}]},"finishReason":"STOP"}],""" +
            """"usageMetadata":{"promptTokenCount":5,"candidatesTokenCount":3,"totalTokenCount":8}}"""

    private fun chatText(text: String): String =
        """{"id":"c-sam","model":"gpt-test","choices":[{"index":0,"delta":{"role":"assistant","content":"$text"}}]}"""

    private val chatStop = """{"id":"c-sam","model":"gpt-test","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}"""

    private fun responsesText(text: String): String =
        """{"type":"response.output_text.delta","item_id":"msg_sam","content_index":0,"delta":"$text"}"""

    private val responsesCompleted =
        """{"type":"response.completed","response":{"id":"resp_sam","model":"gpt-test","status":"completed",""" +
            """"usage":{"input_tokens":5,"output_tokens":3,"total_tokens":8}}}"""

    /** "Hello Sam" with the provider's completion marker. */
    private fun finished(api: Api): String = when (api) {
        Api.CLAUDE -> claudeStart + claudeText("Hello ") + claudeText("Sam") + claudeEnd
        Api.GEMINI -> sse(geminiText("Hello "), geminiLast)
        Api.CHAT_COMPLETIONS -> sse(chatText("Hello "), chatText("Sam"), chatStop, "[DONE]")
        Api.RESPONSES -> sse(responsesText("Hello "), responsesText("Sam"), responsesCompleted)
    }

    /** "Hello " and then a clean close, without the completion marker. */
    private fun cut(api: Api): String = when (api) {
        Api.CLAUDE -> claudeStart + claudeText("Hello ")
        Api.GEMINI -> sse(geminiText("Hello "))
        Api.CHAT_COMPLETIONS -> sse(chatText("Hello "))
        Api.RESPONSES -> sse(responsesText("Hello "))
    }

    /** "Hello " and then an event the decoder must reject. */
    private fun broken(api: Api): String = when (api) {
        Api.CLAUDE -> claudeStart + claudeText("Hello ") +
            typed("content_block_delta", """{"type":"content_block_delta","index":0,"delta":"oops"}""")
        Api.GEMINI -> sse(
            geminiText("Hello "),
            """{"candidates":[{"content":{"role":"model","parts":[{"inlineData":{"mimeType":"application/pdf","data":"AAAA"}}]}}]}""",
        )
        Api.CHAT_COMPLETIONS -> sse(chatText("Hello "), """{"id":"c-sam","choices":[{"index":0,"delta":{"role":"model","content":"x"}}]}""")
        Api.RESPONSES -> sse(responsesText("Hello "), """{"type":"response.output_text.delta","delta":"x"}""")
    }

    @Test
    fun `every protocol finishes a whole reply once`() {
        for (api in Api.entries) {
            val outcome = collectFrom(api, Host(200, finished(api)))
            assertNull("$api failed: ${outcome.failure}", outcome.failure)
            assertEquals("$api reply", "Hello Sam", outcome.text)
            assertEquals("$api finishes once", 1, outcome.finishes)
        }
    }

    @Test
    fun `a clean close before the completion marker is a cut reply on every protocol`() {
        for (api in Api.entries) {
            val outcome = collectFrom(api, Host(200, cut(api)))
            assertEquals("$api still delivers what arrived", "Hello ", outcome.text)
            assertEquals("$api never finishes", 0, outcome.finishes)
            assertTrue(
                "$api must fail with the truncation among its causes, got ${outcome.failure}",
                causes(outcome.failure).any { it is StreamClosedBeforeTerminalException },
            )
        }
        val responsesFailure = collectFrom(Api.RESPONSES, Host(200, cut(Api.RESPONSES))).failure
        assertTrue("got $responsesFailure", responsesFailure is ResponseStreamFailureException)
        assertTrue(
            "the Responses failure says text already reached the chat",
            (responsesFailure as ResponseStreamFailureException).receivedMeaningfulOutput,
        )
    }

    /** "Hello Sam" and the model's word that it is done, but not the transport's own last marker. */
    private fun saidDone(api: Api): String = when (api) {
        Api.CLAUDE -> finished(api).substringBefore("event: message_stop")
        Api.CHAT_COMPLETIONS -> finished(api).substringBefore("data: [DONE]")
        Api.GEMINI, Api.RESPONSES -> finished(api)
    }

    @Test
    fun `a connection that breaks after the model was done leaves the reply whole`() {
        for (api in Api.entries) {
            val outcome = collectFrom(api, Host(200, saidDone(api), breaksWith = IOException("connection reset")))
            assertNull("$api failed: ${outcome.failure}", outcome.failure)
            assertEquals("$api reply", "Hello Sam", outcome.text)
            assertEquals("$api finishes once", 1, outcome.finishes)
        }
    }

    @Test
    fun `a connection that breaks before that is a cut reply`() {
        val reset = IOException("connection reset")
        for (api in Api.entries) {
            val outcome = collectFrom(api, Host(200, cut(api), breaksWith = reset))
            assertEquals("$api still delivers what arrived", "Hello ", outcome.text)
            assertEquals("$api never finishes", 0, outcome.finishes)
            assertTrue("$api got ${outcome.failure}", causes(outcome.failure).any { it.message == reset.message })
        }
        // A blank finish reason on every chunk says nothing about the end.
        val blank = """{"id":"c-sam","choices":[{"index":0,"delta":{"content":"Hello "},"finish_reason":""}]}"""
        val outcome = collectFrom(Api.CHAT_COMPLETIONS, Host(200, sse(blank), breaksWith = reset))
        assertEquals("Hello ", outcome.text)
        assertTrue("got ${outcome.failure}", causes(outcome.failure).any { it.message == reset.message })
    }

    @Test
    fun `an undecodable event is skipped, but it fails a Responses stream`() {
        for (api in listOf(Api.CLAUDE, Api.GEMINI, Api.CHAT_COMPLETIONS)) {
            val outcome = collectFrom(api, Host(200, sse("{not json") + finished(api)))
            assertNull("$api failed: ${outcome.failure}", outcome.failure)
            assertEquals("$api reply", "Hello Sam", outcome.text)
        }
        val failure = collectFrom(Api.RESPONSES, Host(200, sse("{not json") + finished(Api.RESPONSES))).failure
        assertTrue("got $failure", failure is ResponseStreamFailureException)
        val responsesFailure = failure as ResponseStreamFailureException
        assertFalse(responsesFailure.receivedMeaningfulOutput)
        assertTrue(responsesFailure.message.orEmpty().startsWith("Response stream contained invalid JSON"))
    }

    @Test
    fun `an event the decoder rejects ends the stream with that failure`() {
        for (api in listOf(Api.CLAUDE, Api.GEMINI, Api.CHAT_COMPLETIONS)) {
            val outcome = collectFrom(api, Host(200, broken(api)))
            assertEquals("$api still delivers what arrived", "Hello ", outcome.text)
            assertTrue("$api got ${outcome.failure}", outcome.failure is IllegalArgumentException)
        }
        val failure = collectFrom(Api.RESPONSES, Host(200, broken(Api.RESPONSES))).failure
        assertTrue("got $failure", failure is ResponseStreamFailureException)
        val responsesFailure = failure as ResponseStreamFailureException
        assertTrue(responsesFailure.receivedMeaningfulOutput)
        assertTrue("got ${responsesFailure.cause}", responsesFailure.cause is IllegalStateException)
    }

    @Test
    fun `a rejected key is parked and the status and reason kept`() {
        val envelope = """{"error":{"message":"Invalid key for Dana","type":"authentication_error"}}"""
        for (api in Api.entries) {
            val outcome = collectFrom(api, Host(401, envelope, contentType = "application/json"), apiKey = "sk-dana")
            val http = causes(outcome.failure).filterIsInstance<HttpException>().firstOrNull()
            assertEquals("$api keeps the status, got ${outcome.failure}", 401, http?.statusCode)
            assertTrue(
                "$api shows the server's reason, got ${outcome.failure}",
                causes(outcome.failure).any { it.message.orEmpty().contains("Invalid key for Dana") },
            )
            assertTrue(
                "$api parks the key it used",
                FailedKeyStore.parkedUntil(providerId(api), listOf("sk-dana")).getValue("sk-dana") > 0L,
            )
        }
    }

    @Test
    fun `an empty error body keeps the status and the wait the server asked for`() {
        for (api in Api.entries) {
            val host = Host(429, "", contentType = "application/json", headers = mapOf("Retry-After" to "7"))
            val outcome = collectFrom(api, host)
            val http = causes(outcome.failure).filterIsInstance<HttpException>().firstOrNull()
            assertEquals("$api keeps the status, got ${outcome.failure}", 429, http?.statusCode)
            assertEquals("$api keeps Retry-After", 7_000L, http?.retryAfterMs)
        }
    }

    @Test
    fun `a reply that is not an event stream still shows the server's own error`() {
        val envelope = """{"error":{"code":429,"message":"Quota exceeded for Leonie","status":"RESOURCE_EXHAUSTED"}}"""
        for (api in Api.entries) {
            val outcome = collectFrom(api, Host(200, envelope, contentType = "application/json"))
            assertTrue(
                "$api must show the body's message, got ${outcome.failure}",
                causes(outcome.failure).any { it.message.orEmpty().contains("Quota exceeded for Leonie") },
            )
        }
    }

    @Test
    fun `a failure without any cause still fails the attempt`() {
        val failure = sseFailureCause(null, null, "SseTest")
        assertTrue("got $failure", failure is IOException)
        assertEquals("Stream failed without a cause", failure.message)
    }

    @Test
    fun `a broken stream keeps the transport's own failure`() {
        val reset = IOException("connection reset on Sam's router")
        assertSame(reset, sseFailureCause(reset, null, "SseTest"))
    }

    @Test
    fun `an error page that is not JSON keeps its status`() {
        val response = Response.Builder()
            .request(Request.Builder().url("https://chat.example/v1/chat/completions").build())
            .protocol(Protocol.HTTP_1_1)
            .code(503)
            .message("Down")
            .body("<html>Down for Dana</html>".toResponseBody("text/html".toMediaType()))
            .build()
        val failure = sseFailureCause(null, response, "SseTest")
        assertTrue("got $failure", failure is HttpException)
        assertEquals(503, (failure as HttpException).statusCode)
    }
}
