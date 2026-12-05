package me.rerere.ai.util

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** deep-10 02-F1 - bounded reads: full bodies pass, oversized bodies truncate + mark. */
class HttpBodyLimitTest {

    private fun response(body: String): Response = Response.Builder()
        .request(Request.Builder().url("https://example.com/").build())
        .protocol(Protocol.HTTP_1_1)
        .code(200)
        .message("OK")
        .body(body.toResponseBody())
        .build()

    /**
     * A response whose body shares ONE source across [ResponseBody.source] calls and enforces
     * okio's closed-check on it, exactly like a real network body (RealResponseBody wraps the
     * socket source in a RealBufferedSource): closing it once closes it for everyone, and a
     * read after close throws IllegalStateException("closed").
     */
    private fun singleSourceResponse(body: String, code: Int = 401): Response {
        val data = Buffer().writeUtf8(body)
        var closed = false
        val networkLike: Source = object : Source {
            override fun read(sink: Buffer, byteCount: Long): Long {
                if (closed) throw IllegalStateException("closed")
                return data.read(sink, byteCount)
            }

            override fun timeout(): Timeout = Timeout.NONE

            override fun close() {
                closed = true
            }
        }
        val singleUse = object : ResponseBody() {
            private val buffered: BufferedSource = networkLike.buffer()
            override fun contentType() = "application/json".toMediaType()
            override fun contentLength() = data.size
            override fun source(): BufferedSource = buffered
        }
        return Response.Builder()
            .request(Request.Builder().url("https://example.com/").build())
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("Unauthorized")
            .body(singleUse)
            .build()
    }

    @Test
    fun `a body within the cap is returned whole`() {
        assertEquals("hello world", HttpBodyLimit.readCappedString(response("hello world"), 64))
    }

    @Test
    fun `exactly-cap bodies stay unmarked`() {
        val text = HttpBodyLimit.readCappedString(response("y".repeat(100)), 100)
        assertEquals("y".repeat(100), text)
    }

    @Test
    fun `an oversized body is truncated with a marker`() {
        val text = HttpBodyLimit.readCappedString(response("x".repeat(1_000)), 100)
        assertTrue("capped prefix", text.startsWith("x".repeat(100)))
        assertTrue("truncation marker", text.contains("truncated"))
        assertTrue("not the whole body", text.length < 200)
    }

    @Test
    fun `the guarded read never throws on an unreadable body - the stripped-response crash class`() {
        // deep-10 follow-up: SSE onFailure handlers receive okhttp "stripped" responses
        // (EventSource-owned body); reading one threw IllegalStateException on the OkHttp
        // dispatcher and crashed the process on the device (2026-10-14, v270; the same
        // shape shipped in 274 across four providers). The guarded read returns "" and the
        // caller's status-only HttpError path takes over.
        val resp = singleSourceResponse("x")
        HttpBodyLimit.readCappedStringOrEmpty(resp, 64) // first read consumes the body
        assertEquals("", HttpBodyLimit.readCappedStringOrEmpty(resp, 64)) // unreadable -> "" not a crash
        assertEquals("", HttpBodyLimit.readCappedStringOrEmpty(null, 64))
    }

    @Test
    fun `readCappedString closes the response - a second read fails loudly`() {
        // ten-lens 2026-10-12 (R2 P1-1) - regression guard for the ClaudeProvider double-read
        // class: readCappedString closes the response (KDoc contract), so any caller that
        // reads the SAME response twice gets IllegalStateException: closed instead of a real
        // error (which is how every non-max_tokens non-2xx lost its status/body). Callers
        // must read once and reuse the string; this pin keeps the landmine documented and
        // wired to a test.
        val resp = singleSourceResponse("""{"error":{"message":"invalid api key"}}""")
        assertEquals(
            """{"error":{"message":"invalid api key"}}""",
            HttpBodyLimit.readCappedString(resp, 1024),
        )
        val thrown = runCatching { HttpBodyLimit.readCappedString(resp, 1024) }.exceptionOrNull()
        assertTrue("second read must throw IllegalStateException, got $thrown", thrown is IllegalStateException)
    }
}
