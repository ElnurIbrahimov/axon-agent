package me.rerere.rikkahub.data.ai.net

import me.rerere.common.net.withEgressGuard
import me.rerere.common.net.checkProxiedHost
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Through a configured proxy the proxy resolves the target, so GuardedDns never saw the name
 * and a fetch of a LAN host (router admin page, NAS) went out through it.
 */
class EgressGuardProxyTest {

    /** A stand-in HTTP proxy that answers 200 to anything and counts the requests it got. */
    private val proxyRequests = AtomicInteger()
    private val proxySocket = ServerSocket(0)
    private val worker = thread(isDaemon = true) {
        while (!proxySocket.isClosed) {
            val conn = runCatching { proxySocket.accept() }.getOrNull() ?: break
            conn.use { c ->
                val reader = c.getInputStream().bufferedReader()
                reader.readLine() ?: return@use
                generateSequence { reader.readLine()?.takeIf { it.isNotEmpty() } }.count()
                proxyRequests.incrementAndGet()
                c.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok".toByteArray())
                c.getOutputStream().flush()
            }
        }
    }

    @After
    fun tearDown() {
        proxySocket.close()
        worker.join(1_000)
    }

    private val proxied = OkHttpClient.Builder()
        .proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress(InetAddress.getLoopbackAddress(), proxySocket.localPort)))
        .build()
        .withEgressGuard()

    private fun fetch(url: String): Int = proxied.newCall(Request.Builder().url(url).build()).execute().use { it.code }

    private fun assertRefused(url: String) {
        try {
            fetch(url)
            fail("expected $url to be refused")
        } catch (e: UnknownHostException) {
            assertTrue(e.message, e.message!!.contains("blocked_private_address"))
        }
    }

    @Test
    fun `a LAN name is refused before the proxy sees the request`() {
        assertRefused("http://router.lan/admin")
        assertRefused("http://nas/")
        assertRefused("http://printer.local/")
        assertRefused("http://192.168.1.1/")
        assertEquals(0, proxyRequests.get())
    }

    @Test
    fun `a name that resolves to a private address is refused`() {
        val dns = Dns { listOf(InetAddress.getByName("10.0.0.7")) }
        try {
            checkProxiedHost("intranet.example.com", dns)
            fail("expected refusal")
        } catch (e: UnknownHostException) {
            assertTrue(e.message!!.contains("10.0.0.7"))
        }
    }

    @Test
    fun `public and phone-unresolvable names are left to the proxy`() {
        checkProxiedHost("example.com", Dns { listOf(InetAddress.getByName("93.184.216.34")) })
        checkProxiedHost("only-the-proxy-knows.example", Dns { throw UnknownHostException(it) })
    }

    @Test
    fun `a shorter call timeout set by the caller survives the guard`() {
        val searchReads = OkHttpClient.Builder().callTimeout(8, TimeUnit.SECONDS).build()
        assertEquals(8_000, searchReads.withEgressGuard().callTimeoutMillis)
        assertEquals(30_000, OkHttpClient().withEgressGuard().callTimeoutMillis)
        assertEquals(20_000, OkHttpClient().withEgressGuard(callTimeoutMs = 20_000).callTimeoutMillis)
    }
}
