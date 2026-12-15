package me.rerere.common.http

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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * P4/P10: a response is bounded while it is read. An SSE library buffers a whole event into a
 * String before it can be measured, and the MCP SDK decodes a whole JSON-RPC result before its
 * caps apply; both now fail at the limit, having read only a little past it.
 */
class ResponseSizeCapTest {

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

    private fun drain(source: Source) {
        source.buffer().use { it.readByteArray() }
    }

    @Test
    fun `one event past its limit fails while it is read`() {
        val huge = Generated("a", 1_000_000)
        try {
            drain(huge.cappedPerEvent(4096))
            fail("a 1 MB event got through a 4 KB limit")
        } catch (e: ResponseSizeLimitException) {
            assertTrue("it stopped near the limit (${e.message}), read ${huge.served}", huge.served < 64 * 1024)
        }
    }

    @Test
    fun `many small events go on past the per-event limit, in LF, CRLF and CR`() {
        for (eol in listOf("\n", "\r\n", "\r")) {
            val stream = Generated("data: ${"y".repeat(100)}$eol$eol", 200_000)
            drain(stream.cappedPerEvent(4096))
            assertEquals(200_000L, stream.served)
        }
    }

    @Test
    fun `a body past its total limit fails while it is read`() {
        val body = Generated("{\"x\":1}", 1_000_000)
        try {
            drain(body.cappedAt(10_000))
            fail("a 1 MB body got through a 10 KB limit")
        } catch (e: ResponseSizeLimitException) {
            assertTrue("${e.message}, read ${body.served}", body.served < 64 * 1024)
        }
        drain(Generated("z", 10_000).cappedAt(10_000))
    }

    @Test
    fun `the interceptor caps an event stream per event and any other body in total`() {
        fun client(type: String, source: Source) = OkHttpClient.Builder()
            .addInterceptor(responseSizeCap(maxBytes = 10_000, maxEventBytes = 1_000))
            .addInterceptor { chain ->
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("ok")
                    .body(source.buffer().asResponseBody(type.toMediaType(), -1)).build()
            }
            .build()
        fun read(type: String, source: Source) =
            client(type, source).newCall(Request.Builder().url("https://example.com/").build()).execute().use { it.body.bytes().size }

        assertEquals(50_000, read("text/event-stream", Generated("data: 1\n\n", 50_000)))
        for ((type, source) in listOf("text/event-stream" to Generated("b", 50_000), "application/json" to Generated("c", 50_000))) {
            try {
                read(type, source)
                fail("$type got through")
            } catch (e: ResponseSizeLimitException) {
                assertTrue(e.message.orEmpty().isNotEmpty())
            }
        }
    }
}
