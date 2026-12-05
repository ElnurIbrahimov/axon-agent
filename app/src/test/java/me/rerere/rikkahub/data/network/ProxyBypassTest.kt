package me.rerere.rikkahub.data.network

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.net.UnknownHostException
import me.rerere.rikkahub.data.ai.net.GuardedDns
import me.rerere.rikkahub.data.ai.net.checkProxiedHost
import okhttp3.Dns
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A model server on the phone or the LAN (Ollama on localhost, LM Studio on box.lan or
 * 192.168.1.20) was sent through the in-app proxy, which cannot reach it. Such hosts now go
 * direct, where the egress guard still checks them.
 */
class ProxyBypassTest {

    private val configured = Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("proxy.example", 8080))

    private class RecordingSelector(private val answer: List<Proxy>) : ProxySelector() {
        val asked = mutableListOf<URI>()
        override fun select(uri: URI): List<Proxy> = answer.also { asked += uri }
        override fun connectFailed(uri: URI, sa: SocketAddress, ioe: IOException) = Unit
    }

    private val lanNames = listOf(
        "localhost", "LOCALHOST", "ollama.localhost", "nas.local", "nas.local.", "box.lan",
        "printer.home.arpa", "desktop", "mylocal", "llama.internal", "nas.home", "router.localdomain",
    )

    private val publicNames = listOf("api.openai.com", "openrouter.ai", "api.deepseek.com", "localhost.example.com", "lan.example.com")

    @Test
    fun `local and LAN hosts bypass the proxy`() {
        (lanNames + listOf("127.0.0.1", "192.168.1.20", "10.0.0.5", "172.16.3.4", "100.101.102.103", "[::1]", "::1", "fd12:3456::1"))
            .forEach { host -> assertTrue(host, bypassesProxy(host)) }
    }

    @Test
    fun `public hosts keep the proxy`() {
        (publicNames + listOf("8.8.8.8", "2001:4860:4860::8888", ""))
            .forEach { host -> assertFalse(host, bypassesProxy(host)) }
        assertFalse("no host", bypassesProxy(null))
    }

    @Test
    fun `the bypass list is the egress guard's LAN list`() {
        // A name the guard refuses on a proxied hop as LAN-only is exactly a name that goes direct.
        val publicDns = Dns { listOf(InetAddress.getByAddress(it, byteArrayOf(8, 8, 8, 8))) }
        lanNames.forEach { host ->
            assertThrows(host, UnknownHostException::class.java) { checkProxiedHost(host, publicDns) }
        }
        publicNames.forEach { host -> checkProxiedHost(host, publicDns) }
    }

    @Test
    fun `a LAN host goes direct even with a proxy set, a public one still uses it`() {
        val system = RecordingSelector(listOf(Proxy.NO_PROXY))
        assertEquals(listOf(Proxy.NO_PROXY), selectProxy(URI("http://localhost:11434/v1/chat/completions"), configured, system))
        assertEquals(listOf(Proxy.NO_PROXY), selectProxy(URI("http://192.168.1.20:1234/v1"), configured, system))
        assertEquals(listOf(configured), selectProxy(URI("https://api.openai.com/v1"), configured, system))
        assertTrue("the system selector is not asked when a proxy is set", system.asked.isEmpty())
    }

    @Test
    fun `without a proxy set, a LAN host skips the system proxy and a public one asks it`() {
        val systemProxy = Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("corp.example", 3128))
        val system = RecordingSelector(listOf(systemProxy))
        assertEquals(listOf(Proxy.NO_PROXY), selectProxy(URI("http://box.lan:8080/v1"), null, system))
        assertTrue(system.asked.isEmpty())
        assertEquals(listOf(systemProxy), selectProxy(URI("https://api.openai.com/v1"), null, system))
    }

    @Test
    fun `a direct LAN route is still checked by GuardedDns`() {
        val lan = Dns { listOf(InetAddress.getByAddress(it, byteArrayOf(192.toByte(), 168.toByte(), 1, 20))) }
        assertThrows(UnknownHostException::class.java) { GuardedDns(lan).lookup("box.lan") }
    }
}
