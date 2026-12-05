package me.rerere.ai.provider.providers.openai

import java.io.EOFException
import java.io.IOException
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.HttpException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-10-22 ten-lens L02-3 - an empty-body HTTP failure must keep its status code.
 *
 * okhttp's SSE plumbing calls onFailure with BOTH a throwable (EOF / "unexpected end of
 * stream") and the unsuccessful Response. The throwable used to win, so the status vanished;
 * `failoverReasonFor` reads HttpException.statusCode from the cause chain, which made 429/5xx
 * un-failoverable and 4xx retryable.
 */
class ResponseStreamFailureTest {

    private fun response(code: Int): Response = Response.Builder()
        .request(Request.Builder().url("https://api.openai.com/v1/responses").build())
        .protocol(Protocol.HTTP_2)
        .code(code)
        .message("test")
        .body("".toResponseBody(null))
        .build()

    @Test
    fun `an empty-body 429 keeps its status and chains the transport error`() {
        val eof = EOFException("unexpected end of stream")
        val failure = responseStreamFailure(eof, response(429))

        assertTrue("must be status-carrying", failure is HttpException)
        assertEquals(429, (failure as HttpException).statusCode)
        assertSame(eof, failure.cause)
    }

    @Test
    fun `a 5xx keeps its status`() {
        val failure = responseStreamFailure(IOException("boom"), response(503))
        assertEquals(503, (failure as HttpException).statusCode)
    }

    @Test
    fun `a 4xx keeps its status so it is not retried`() {
        val failure = responseStreamFailure(IOException("bad request"), response(400))
        assertEquals(400, (failure as HttpException).statusCode)
    }

    @Test
    fun `a successful response hands back the transport error unchanged`() {
        val boom = IOException("socket closed")
        assertSame(boom, responseStreamFailure(boom, response(200)))
    }

    @Test
    fun `no response and no throwable still yields an IOException`() {
        assertTrue(responseStreamFailure(null, null) is IOException)
    }

    @Test
    fun `a stream that only said it was working fails without partial output`() = runBlocking {
        // response.created and response.in_progress decode to heartbeats: proof of life, not output.
        val body = "data: {\"type\":\"response.created\"}\n\ndata: {\"type\":\"response.in_progress\"}\n\n"
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody("text/event-stream".toMediaType()))
                .build()
        }.build()
        val failure = withTimeout(5_000) {
            runCatching {
                ResponseAPI(client).streamText(
                    providerSetting = ProviderSetting.OpenAI(apiKey = "sk-test", baseUrl = "https://api.openai.com/v1", useResponseApi = true),
                    messages = listOf(UIMessage.user("hi")),
                    params = TextGenerationParams(model = Model(modelId = "gpt-test")),
                ).toList()
            }.exceptionOrNull()
        }
        assertTrue("got $failure", failure is ResponseStreamFailureException)
        assertFalse((failure as ResponseStreamFailureException).receivedMeaningfulOutput)
    }
}
