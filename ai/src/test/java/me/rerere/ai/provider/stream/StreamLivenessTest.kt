package me.rerere.ai.provider.stream

import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.ai.ui.StreamChunk
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * okhttp-sse drops ":" comment lines before the listener, so a host that only sends keep-alive
 * comments while its model thinks produced no chunk and the stall watchdog killed it. Bytes on
 * the wire now count: each read that returns bytes stamps the clock, and a ticker turns a stamp
 * since the last tick into one Heartbeat.
 */
class StreamLivenessTest {

    @Test
    fun `a read that returns bytes stamps the clock, an exhausted read does not`() {
        var now = 100L
        val liveness = StreamLiveness(clock = { now })
        val source = Buffer().writeUtf8(": OPENROUTER PROCESSING\n\n").countingBytes(liveness)

        assertEquals(0L, liveness.lastByteAt)
        assertTrue(source.read(Buffer(), 8192) > 0)
        assertEquals(100L, liveness.lastByteAt)

        now = 200L
        assertEquals(-1L, source.read(Buffer(), 8192))
        assertEquals(100L, liveness.lastByteAt)
    }

    @Test
    fun `a client with byte liveness stamps the clock as the body is read`() {
        val liveness = StreamLiveness(clock = { 7L })
        val server = ServerSocket(0, 5, InetAddress.getLoopbackAddress())
        thread(isDaemon = true) {
            server.accept().use { socket ->
                val reader = socket.getInputStream().bufferedReader()
                var line = reader.readLine()
                while (!line.isNullOrEmpty()) line = reader.readLine()
                val body = ": keep-alive\n\n"
                socket.getOutputStream().write(
                    ("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nContent-Length: ${body.length}\r\n" +
                        "Connection: close\r\n\r\n$body").toByteArray(),
                )
            }
        }
        server.use {
            val client = OkHttpClient().withByteLiveness(liveness)
            client.newCall(Request.Builder().url("http://127.0.0.1:${server.localPort}/stream").build()).execute().use { response ->
                // The headers alone are not body bytes.
                assertEquals(0L, liveness.lastByteAt)
                assertEquals(": keep-alive\n\n", response.body.string())
            }
            assertEquals(7L, liveness.lastByteAt)
        }
    }

    @Test
    fun `a tick sends one heartbeat for bytes since the last tick and none for silence`() = runBlocking {
        var now = 0L
        val liveness = StreamLiveness(clock = { ++now })
        val received = Channel<StreamChunk>(Channel.UNLIMITED)
        val collector = launch {
            callbackFlow {
                val beats = launchByteHeartbeats(liveness, tickMs = 10)
                awaitClose { beats.cancel() }
            }.collect { received.send(it) }
        }

        delay(60)
        assertTrue("silence sends no heartbeat", received.tryReceive().isFailure)

        liveness.touch()
        assertEquals(StreamChunk.Heartbeat, withTimeout(2_000) { received.receive() })
        delay(60)
        assertTrue("no new bytes, no new heartbeat", received.tryReceive().isFailure)

        collector.cancel()
    }
}
