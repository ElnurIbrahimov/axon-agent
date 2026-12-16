package me.rerere.rikkahub.data.ai.mcp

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
import okio.blackholeSink
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * P4: the MCP SDK decodes a whole JSON-RPC result before the text and image caps apply, so a
 * server that sends 300 MB had it in memory first. The client now stops at 16 MB while reading:
 * a JSON body in total, an event stream per event (the SSE transport's stream lives for the
 * whole session).
 */
class McpResponseCapTest {

    /** [total] bytes of [pattern] repeated, made as they are read. */
    private class Generated(private val pattern: String, private val total: Long) : Source {
        var served = 0L
        private val bytes = pattern.toByteArray()

        override fun read(sink: Buffer, byteCount: Long): Long {
            if (served >= total) return -1
            val n = minOf(byteCount, total - served, 64L * 1024).toInt()
            repeat(n) { i -> sink.writeByte(bytes[((served + i) % bytes.size).toInt()].toInt()) }
            served += n
            return n.toLong()
        }

        override fun timeout(): Timeout = Timeout.NONE
        override fun close() {}
    }

    private fun read(type: String, source: Generated): Long {
        val client = OkHttpClient.Builder()
            .addInterceptor(mcpResponseCap())
            .addInterceptor { chain ->
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("ok")
                    .body(source.buffer().asResponseBody(type.toMediaType(), -1)).build()
            }
            .build()
        return client.newCall(Request.Builder().url("https://mcp.example.com/mcp").build()).execute().use { response ->
            response.body.source().readAll(blackholeSink())
        }
    }

    @Test
    fun `a result past 16 MB fails while it is read`() {
        val body = Generated("{\"jsonrpc\":\"2.0\"}", 40L * 1024 * 1024)
        try {
            read("application/json", body)
            fail("a 40 MB result got through")
        } catch (e: ResponseSizeLimitException) {
            assertTrue("${e.message}: read ${body.served}", body.served < MAX_MCP_RESPONSE_BYTES + 1024 * 1024)
        }
        val event = Generated("x", 40L * 1024 * 1024)
        try {
            read("text/event-stream", event)
            fail("a 40 MB event got through")
        } catch (e: ResponseSizeLimitException) {
            assertTrue("${e.message}: read ${event.served}", event.served < MAX_MCP_RESPONSE_BYTES + 1024 * 1024)
        }
    }

    @Test
    fun `a long SSE session of ordinary events goes on`() {
        val stream = Generated("event: message\ndata: {\"id\":1}\n\n", 20L * 1024 * 1024)
        assertEquals(20L * 1024 * 1024, read("text/event-stream", stream))
    }
}
