package me.rerere.ai.provider.stream

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.ai.ui.StreamChunk
import me.rerere.common.http.ResponseSizeLimitException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P10: okhttp-sse buffers a whole event into a String before the listener sees it, so the
 * per-event limit used to run only after the event was in memory. It now holds while the bytes
 * are read: a stream whose one event never ends fails near the limit.
 */
class SseEventCapTest {

    /** [total] bytes of [pattern] repeated, made as they are read, counting what was read. */
    private class Generated(private val pattern: String, private val total: Long) : Source {
        var served = 0L
        private val bytes = pattern.toByteArray()

        override fun read(sink: Buffer, byteCount: Long): Long {
            if (served >= total) return -1
            val n = minOf(byteCount, total - served, 8192L).toInt()
            repeat(n) { i -> sink.writeByte(bytes[((served + i) % bytes.size).toInt()].toInt()) }
            served += n
            return n.toLong()
        }

        override fun timeout(): Timeout = Timeout.NONE
        override fun close() {}
    }

    private val quiet = object : StreamChunkDecoder {
        override fun accept(event: SseEvent): DecodeResult = DecodeResult()
        override fun onClosed(): List<StreamChunk> = emptyList()
    }

    @Test
    fun `P10, an event past its limit fails the stream while it is read`() = runBlocking {
        val body = Generated("data: ${"a".repeat(64)}", 2L * 1024 * 1024)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("ok")
                .body(body.buffer().asResponseBody("text/event-stream".toMediaType(), -1)).build()
        }.build()
        val flow = sseChunkFlow(client, "SseEventCapTest", maxEventBytes = 4096) {
            SseStream(Request.Builder().url("https://example.com/v1/chat").build(), quiet)
        }
        val failure = try {
            withTimeout(10_000) { flow.collect { } }
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            e
        }
        assertTrue("the stream failed at the limit, not after the event: $failure", generateSequence(failure) { it.cause }.any { it is ResponseSizeLimitException })
        assertTrue("read ${body.served} bytes of a 2 MB event", body.served < 64 * 1024)
    }
}
