package me.rerere.common.net

import okhttp3.Dns
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.InetAddress
import java.net.UnknownHostException

class PrivateAddressGuardTest {

    private fun fixedDns(vararg ips: String) = Dns { _ ->
        ips.map { InetAddress.getByName(it) }
    }

    @Test
    fun `public address resolves normally`() {
        val dns = GuardedDns(fixedDns("93.184.216.34"), allowPrivate = false)

        val out = dns.lookup("example.com")

        assertEquals(1, out.size)
    }

    @Test
    fun `loopback is blocked`() {
        val dns = GuardedDns(fixedDns("127.0.0.1"), allowPrivate = false)

        try {
            dns.lookup("localhost")
            fail("expected UnknownHostException")
        } catch (e: UnknownHostException) {
            assertTrue(e.message!!.contains("blocked_private_address"))
        }
    }

    @Test
    fun `private ranges are blocked`() {
        listOf("10.0.0.5", "192.168.1.10", "172.16.0.3", "169.254.169.254").forEach { ip ->
            val dns = GuardedDns(fixedDns(ip), allowPrivate = false)
            try {
                dns.lookup("target.example")
                fail("expected UnknownHostException for $ip")
            } catch (e: UnknownHostException) {
                assertTrue(e.message!!.contains("blocked_private_address"))
            }
        }
    }

    @Test
    fun `ipv6 loopback and unique local are blocked`() {
        listOf("::1", "fd00::1", "fc00::1").forEach { ip ->
            val dns = GuardedDns(fixedDns(ip), allowPrivate = false)
            try {
                dns.lookup("target.example")
                fail("expected UnknownHostException for $ip")
            } catch (e: UnknownHostException) {
                assertTrue(e.message!!.contains("blocked_private_address"))
            }
        }
    }

    @Test
    fun `hostIsBlockedLiteral refuses private ip literals and passes public ones`() {
        // Covers the literal-IP hosts OkHttp routes without consulting GuardedDns.
        listOf("127.0.0.1", "192.168.1.1", "169.254.169.254", "::1", "fd00::1").forEach { host ->
            assertTrue("$host should be blocked", hostIsBlockedLiteral(host))
        }
        listOf("8.8.8.8", "2001:4860:4860::8888", "example.com").forEach { host ->
            assertFalse("$host should be allowed", hostIsBlockedLiteral(host))
        }
    }

    @Test
    fun `hostIsBlockedLiteral treats null and blank as unblocked`() {
        assertFalse(hostIsBlockedLiteral(null))
        assertFalse(hostIsBlockedLiteral(""))
        assertFalse(hostIsBlockedLiteral("  "))
    }

    @Test
    fun `proxied LAN names are refused and a caller's shorter call timeout survives`() {
        for (host in listOf("router.lan", "nas", "printer.local", "localhost")) {
            try {
                checkProxiedHost(host, Dns { listOf(InetAddress.getByName("93.184.216.34")) })
                fail("expected $host to be refused")
            } catch (e: UnknownHostException) {
                assertTrue(e.message!!.contains("blocked_private_address"))
            }
        }
        checkProxiedHost("example.com", Dns { listOf(InetAddress.getByName("93.184.216.34")) })
        val short = okhttp3.OkHttpClient.Builder().callTimeout(8, java.util.concurrent.TimeUnit.SECONDS).build()
        assertEquals(8_000, short.withEgressGuard().callTimeoutMillis)
        assertEquals(30_000, okhttp3.OkHttpClient().withEgressGuard().callTimeoutMillis)
    }

    /**
     * E8: `:ai`, `:search` and `:app` share this one guard, and each layers its own policy on top
     * (the app's My servers and MCP rules, `:ai`'s provider host): a policy lets through only the
     * private answers it names, and an allow-all policy skips the proxied-host check.
     */
    @Test
    fun `E8, a policy layered on the shared guard allows only what it names`() {
        val nas = object : PrivateAddressPolicy {
            override fun allowsPrivate(host: String, address: InetAddress?) = host == "nas.lan"
        }
        assertEquals(1, GuardedDns(fixedDns("192.168.1.30"), nas).lookup("nas.lan").size)
        try {
            GuardedDns(fixedDns("192.168.1.30"), nas).lookup("other.lan")
            fail("expected other.lan to be refused")
        } catch (e: UnknownHostException) {
            assertTrue(e.message!!.contains("blocked_private_address"))
        }
        checkProxiedHost("nas.lan", policy = nas)
        checkEgressHop("printer.lan", java.net.Proxy.Type.HTTP, null, PrivateAddressPolicy.ALLOW_PRIVATE)
        try {
            checkEgressHop("printer.lan", java.net.Proxy.Type.HTTP, null, PrivateAddressPolicy.PUBLIC_ONLY)
            fail("expected a proxied LAN name to be refused")
        } catch (e: UnknownHostException) {
            assertTrue(e.message!!.contains("blocked_private_address"))
        }
        assertTrue(hostIsBlockedLiteral("10.0.0.1"))
        assertFalse(hostIsBlockedLiteral("10.0.0.1", PrivateAddressPolicy.ALLOW_PRIVATE))
        assertTrue("CGNAT is not site-local but is private", InetAddress.getByName("100.64.0.1").isBlockedTarget())
        assertFalse(InetAddress.getByName("93.184.216.34").isBlockedTarget())
    }
}
