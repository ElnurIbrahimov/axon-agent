package me.rerere.ai.provider.providers.openai

import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * An OpenAI-compatible image response may return a URL instead of image bytes, and the app
 * fetched whatever address it named: a hostile or compromised endpoint could point the phone at
 * the cloud metadata address or a LAN admin page and get the answer back as an "image". The
 * provider's own host stays reachable, since local servers (LM Studio, Ollama) live on
 * localhost or the LAN and link to their own images.
 */
class GeneratedImageUrlGuardTest {

    /** Answers each connection with a 3-byte PNG-typed body; counts connections. */
    private fun imageServer(): Pair<ServerSocket, AtomicInteger> {
        val server = ServerSocket(0, 5, InetAddress.getLoopbackAddress())
        val connections = AtomicInteger()
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                connections.incrementAndGet()
                socket.use {
                    val input = it.getInputStream().bufferedReader()
                    var line = input.readLine()
                    while (!line.isNullOrEmpty()) line = input.readLine()
                    it.getOutputStream().write(
                        "HTTP/1.1 200 OK\r\nContent-Type: image/png\r\nContent-Length: 3\r\nConnection: close\r\n\r\nabc"
                            .toByteArray(),
                    )
                }
            }
        }
        return server to connections
    }

    @Test
    fun `a private address named by a remote provider is never contacted`() = runBlocking {
        val (server, connections) = imageServer()
        server.use {
            listOf(
                "http://127.0.0.1:${server.localPort}/image.png",
                "http://localhost:${server.localPort}/image.png",
            ).forEach { url ->
                val result = runCatching { downloadGeneratedImage(OkHttpClient(), url, providerHost = "api.example.com") }
                assertTrue("$url must be refused", result.isFailure)
            }
            Thread.sleep(200)
            assertEquals(0, connections.get())
        }
    }

    @Test
    fun `a local provider can still link to its own images`() = runBlocking {
        val (server, _) = imageServer()
        server.use {
            val item = downloadGeneratedImage(
                OkHttpClient(),
                "http://127.0.0.1:${server.localPort}/image.png",
                providerHost = "127.0.0.1",
            )
            assertEquals("image/png", item.mimeType)
        }
    }
}
