package me.rerere.ai.provider.providers.openai

import kotlin.concurrent.thread
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.stream.ProviderInterruptedException
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.KeyRoulette
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Pipe
import okio.buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * A gateway that sends the last chunk with its finish reason and then holds the socket open
 * used to hit the gap watchdog after real output, so a finished reply got an error card and its
 * tool calls never ran. After a finish reason the stream now completes once it has been quiet
 * for the grace period.
 */
class ChatCompletionsFinishGraceTest {

    private var savedGrace = 0L

    @Before
    fun shortGrace() {
        savedGrace = FINISH_GRACE_MS
        FINISH_GRACE_MS = 50L
    }

    @After
    fun restoreGrace() {
        FINISH_GRACE_MS = savedGrace
    }

    /** A host whose body gets [events] and is never closed. */
    private fun neverClosingApi(vararg events: String): Pair<ChatCompletionsAPI, Pipe> {
        val pipe = Pipe(1L shl 20)
        val sink = pipe.sink.buffer()
        events.forEach { sink.writeUtf8("data: $it\n\n") }
        sink.flush()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(pipe.source.buffer().asResponseBody("text/event-stream".toMediaType()))
                .build()
        }.build()
        return ChatCompletionsAPI(client, KeyRoulette.default()) to pipe
    }

    private fun ChatCompletionsAPI.stream() = runBlocking {
        streamText(
            providerSetting = ProviderSetting.OpenAI(apiKey = "sk-test", baseUrl = "https://gateway.example/v1"),
            messages = listOf(UIMessage.user("hi")),
            params = TextGenerationParams(model = Model(modelId = "gpt-test")),
        )
    }

    private val stopped = """{"id":"r1","choices":[{"index":0,"delta":{"content":"Done."},"finish_reason":"stop"}]}"""

    @Test
    fun `a finish reason on a socket that never closes completes after the grace`() = runBlocking {
        val (api, pipe) = neverClosingApi(stopped)
        val chunks = withTimeout(5_000) { api.stream().toList() }
        val finish = chunks.filterIsInstance<StreamChunk.Finish>().single()
        assertEquals("stop", finish.finishReason)
        assertEquals("Done.", chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text })
        pipe.sink.close()
    }

    @Test
    fun `a DeepSeek interruption on a socket that never closes still fails the attempt`() = runBlocking {
        val (api, pipe) = neverClosingApi(
            """{"id":"r1","choices":[{"index":0,"delta":{"content":"Half"},"finish_reason":"insufficient_system_resource"}]}""",
        )
        val failure = withTimeout(5_000) { runCatching { api.stream().toList() }.exceptionOrNull() }
        assertTrue("got $failure", failure is ProviderInterruptedException)
        pipe.sink.close()
    }

    @Test
    fun `a blank finish reason does not start the grace`() = runBlocking {
        val (api, pipe) = neverClosingApi(
            """{"id":"r1","choices":[{"index":0,"delta":{"content":"Still going"},"finish_reason":""}]}""",
        )
        assertNull(withTimeoutOrNull(500) { api.stream().toList() })
        pipe.sink.close()
    }

    @Test
    fun `empty keep-alive events after the finish reason do not hold the stream open`() = runBlocking {
        val (api, pipe) = neverClosingApi(stopped)
        // An empty delta decodes to a heartbeat: the host is alive, but nothing new arrived.
        val keepAlive = thread(isDaemon = true) {
            runCatching {
                val sink = pipe.sink.buffer()
                repeat(300) {
                    sink.writeUtf8("data: {\"id\":\"r1\",\"choices\":[{\"index\":0,\"delta\":{}}]}\n\n").flush()
                    Thread.sleep(10)
                }
            }
        }
        val chunks = withTimeout(1_500) { api.stream().toList() }
        assertEquals("stop", chunks.filterIsInstance<StreamChunk.Finish>().single().finishReason)
        keepAlive.interrupt()
        keepAlive.join(1_000)
        // The stream closed the pipe's source when it finished, and the writer may have left
        // heartbeats nobody will read: okio's Pipe.sink.close() then throws "source is closed"
        // (CI run 47588665382, twice). cancel() drops them first and fails any late write.
        pipe.cancel()
        pipe.sink.close()
    }

    @Test
    fun `a finish reason a later chunk blanks again stops the grace`() = runBlocking {
        val (api, pipe) = neverClosingApi(
            stopped,
            """{"id":"r1","choices":[{"index":0,"delta":{"content":" And more."},"finish_reason":""}]}""",
        )
        assertNull(withTimeoutOrNull(500) { api.stream().toList() })
        pipe.sink.close()
    }
}
