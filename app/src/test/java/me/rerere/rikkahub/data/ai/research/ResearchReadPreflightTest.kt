package me.rerere.rikkahub.data.ai.research

import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The egress guard refuses a private IP literal in a network interceptor, which OkHttp runs
 * after the connection is open: a research source pointing at 127.0.0.1 or 192.168.x.x still
 * got a TCP handshake (a port probe of the user's network) before the read failed.
 */
class ResearchReadPreflightTest {

    @Test
    fun `a private literal is refused before any connection is opened`() = runBlocking {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            server.soTimeout = 1_000
            val url = "http://127.0.0.1:${server.localPort}/page"
            val read = readViaHttp(OkHttpClient(), null, ResearchSource("a", "t", url, "127.0.0.1"))

            assertTrue(read.readError.orEmpty(), read.readError.orEmpty().startsWith("blocked_private_address"))
            val connected = try {
                server.accept().close()
                true
            } catch (_: SocketTimeoutException) {
                false
            }
            assertFalse("no connection may reach a private address", connected)
        }
    }
}
