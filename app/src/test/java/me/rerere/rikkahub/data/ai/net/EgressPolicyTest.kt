package me.rerere.rikkahub.data.ai.net

import me.rerere.common.net.withEgressGuard
import me.rerere.common.net.GuardedDns
import me.rerere.common.net.hostIsBlockedLiteral
import me.rerere.common.net.checkEgressHop
import me.rerere.common.net.checkProxiedHost
import android.app.Application
import androidx.startup.AppInitializer
import androidx.startup.Initializer
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.UnknownHostException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.uuid.Uuid

/**
 * My servers (Settings › Network): the hosts he lists, and the only private addresses the built-in
 * web tool may reach, in runs he is present for.
 *
 * Robolectric only for OkHttp's public suffix list (a star over a public suffix is refused), which
 * OkHttp reads from the app's assets.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class EgressPolicyTest {

    @Before
    fun publicSuffixList() {
        @Suppress("UNCHECKED_CAST")
        val okHttpInit = Class.forName("okhttp3.internal.platform.PlatformInitializer") as Class<out Initializer<Any>>
        AppInitializer.getInstance(RuntimeEnvironment.getApplication()).initializeComponent<Any>(okHttpInit)
    }

    private fun refusal(raw: String): MyServerRefusal? = (MyServers.parse(raw) as? MyServerParse.Refused)?.reason

    private fun entry(raw: String): MyServerEntry =
        (MyServers.parse(raw) as? MyServerParse.Ok)?.entry ?: error("expected '$raw' to be accepted, got ${MyServers.parse(raw)}")

    @Test
    fun overBroadAndLoopbackEntriesRejected() {
        for (raw in listOf("0/0", "0.0.0.0/0", "::/0", "10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/15", "fd00::/8", "fd00::/47", "*", "*.")) {
            assertEquals(raw, MyServerRefusal.TOO_BROAD, refusal(raw))
        }
        for (raw in listOf(
            "127.0.0.1", "127.0.0.0/16", "::1", "0.0.0.0", "localhost", "LocalHost.", "box.localhost", "*.localhost",
            "169.254.169.254", "169.254.0.0/16", "fe80::1", "fe80::/64", "224.0.0.1", "239.1.0.0/16", "ff02::1",
            "metadata.google.internal",
            // Fix round 1, m10: all of 0.0.0.0/8 ("this network"), not only 0.0.0.0.
            "0.0.0.1", "0.1.0.0/16",
        )) {
            assertEquals(raw, MyServerRefusal.NEVER_REACHABLE, refusal(raw))
        }
        // Carrier-grade NAT: a carrier's other customers can sit there, so only a /24 or narrower.
        for (raw in listOf("100.64.0.0/16", "100.100.0.0/23", "100.127.0.0/20")) {
            assertEquals(raw, MyServerRefusal.CARRIER_NAT, refusal(raw))
        }
        // A star over a public suffix lets anyone's site in.
        for (raw in listOf("*.com", "*.co.uk", "*.ts.net", "*.amazonaws.com")) {
            assertEquals(raw, MyServerRefusal.BROAD_WILDCARD, refusal(raw))
        }
        for (raw in listOf("", "   ", "not a host!", "999.1.1.1", "192.168.1", "192.168.1.0/33", "fd00::/129", "192.168.1.0/x")) {
            assertEquals(raw, MyServerRefusal.NOT_A_HOST, refusal(raw))
        }
    }

    @Test
    fun namesWildcardsIpsAndRangesParse() {
        assertEquals(MyServerEntry.Name("nas.lan"), entry("nas.lan"))
        assertEquals(MyServerEntry.Name("nas.lan"), entry("  NAS.Lan. "))
        assertEquals("a pasted URL keeps its host", MyServerEntry.Name("nas.lan"), entry("http://nas.lan:8080/admin"))
        assertEquals("an entry covers every port", MyServerEntry.Name("nas.lan"), entry("nas.lan:8080"))
        assertEquals("192.168.1.5", entry("192.168.1.5:8080").text)
        assertEquals("fd00::5", entry("[fd00::5]:8080").text)
        assertEquals("a single label is a LAN name", MyServerEntry.Name("nas"), entry("nas"))
        assertEquals(MyServerEntry.Name("homeassistant.local"), entry("homeassistant.local"))
        assertEquals(MyServerEntry.Name("pi.tail1234.ts.net"), entry("pi.tail1234.ts.net"))
        assertEquals(MyServerEntry.Suffix("lan"), entry("*.lan"))
        assertEquals(MyServerEntry.Suffix("home.arpa"), entry("*.home.arpa"))
        assertEquals(MyServerEntry.Suffix("tail1234.ts.net"), entry("*.tail1234.ts.net"))
        assertEquals(MyServerEntry.Suffix("home.example.com"), entry("*.home.example.com"))

        assertEquals("192.168.1.20", entry("192.168.1.20").text)
        assertEquals("100.101.102.103", entry("100.101.102.103").text)
        assertEquals("fd00::5", entry("[fd00::5]").text)
        assertEquals("192.168.1.0/24", entry("192.168.1.0/24").text)
        assertEquals("host bits are dropped", "192.168.1.0/24", entry("192.168.1.77/24").text)
        assertEquals("10.20.0.0/16", entry("10.20.0.0/16").text)
        assertEquals("100.64.5.0/24", entry("100.64.5.0/24").text)
        assertEquals("fd7a:115c:a1e0::/48", entry("fd7a:115c:a1e0::/48").text)
        assertTrue(entry("192.168.1.0/24") is MyServerEntry.Range)
        assertTrue(entry("192.168.1.20") is MyServerEntry.Ip)
    }

    // ---- M2: the policy -------------------------------------------------------------------

    private val mine = listOf("nas.lan", "nas2.lan", "192.168.1.20", "10.20.30.0/24")

    private fun policy(vararg raw: String, interactive: Boolean = true): EgressPolicy =
        EgressPolicy.myServers(MyServers.entries(raw.toList()), interactive)

    private fun ip(literal: String): InetAddress = InetAddress.getByName(literal)

    private fun dns(vararg answers: Pair<String, String>): Dns = Dns { host ->
        answers.filter { it.first == host }.map { ip(it.second) }.ifEmpty { throw UnknownHostException(host) }
    }

    private fun assertRefused(what: String, block: () -> Unit) {
        try {
            block()
            fail("expected $what to be refused")
        } catch (e: UnknownHostException) {
            assertTrue(e.message, e.message!!.contains("blocked_private_address"))
        }
    }

    @Test
    fun listedIpReachableInteractive() {
        val p = policy(*mine.toTypedArray())
        assertFalse(hostIsBlockedLiteral("192.168.1.20", p.startingAt("192.168.1.20")))
        assertTrue("an unlisted neighbour", hostIsBlockedLiteral("192.168.1.21", p.startingAt("192.168.1.21")))
        assertTrue("no policy: refused as before", hostIsBlockedLiteral("192.168.1.20"))
        // A listed name reaches whatever private address it resolves to.
        val guarded = GuardedDns(dns("nas.lan" to "192.168.1.77"), p.startingAt("nas.lan"))
        assertEquals(listOf(ip("192.168.1.77")), guarded.lookup("nas.lan"))
        // Public answers never needed a list.
        assertEquals(listOf(ip("93.184.216.34")), GuardedDns(dns("example.com" to "93.184.216.34"), p).lookup("example.com"))
    }

    @Test
    fun aListedNameNeverReachesLoopbackOrLinkLocal() {
        val p = policy("nas.lan").startingAt("nas.lan")
        assertRefused("loopback") { GuardedDns(dns("nas.lan" to "127.0.0.1"), p).lookup("nas.lan") }
        assertRefused("metadata") { GuardedDns(dns("nas.lan" to "169.254.169.254"), p).lookup("nas.lan") }
        assertRefused("a private answer smuggled next to loopback") {
            GuardedDns(dns("nas.lan" to "192.168.1.5", "nas.lan" to "127.0.0.1"), p).lookup("nas.lan")
        }
    }

    @Test
    fun unlistedNameResolvingToListedIpRefused() {
        // DNS rebinding: a name he never listed, answering with an address he did.
        val p = policy(*mine.toTypedArray())
        assertRefused("rebind.example.com") {
            GuardedDns(dns("rebind.example.com" to "192.168.1.20"), p.startingAt("rebind.example.com")).lookup("rebind.example.com")
        }
    }

    @Test
    fun cidrAppliesToLiteralsOnly() {
        val p = policy("10.20.30.0/24")
        assertFalse(hostIsBlockedLiteral("10.20.30.77", p.startingAt("10.20.30.77")))
        assertTrue(hostIsBlockedLiteral("10.20.31.1", p.startingAt("10.20.31.1")))
        assertRefused("a name inside the range") {
            GuardedDns(dns("box.lan" to "10.20.30.77"), p.startingAt("box.lan")).lookup("box.lan")
        }
    }

    @Test
    fun unattendedIgnoresList() {
        assertTrue(hostIsBlockedLiteral("192.168.1.20", policy(*mine.toTypedArray(), interactive = false).startingAt("192.168.1.20")))
        // A cron run, its pinned web_fetch included, and a run with no conversation (a workflow, a
        // direct-mode job) are unattended.
        val cron = Uuid.random()
        HeadlessConversations.mark(cron)
        try {
            val pinned = ToolInvocationContext(
                callerConversationId = cron.toString(),
                isHeadless = true,
                pinnedCalls = setOf("web_fetch::{\"url\":\"http://192.168.1.20/status\"}"),
            )
            assertTrue(hostIsBlockedLiteral("192.168.1.20", egressPolicyFor(mine, pinned).startingAt("192.168.1.20")))
            assertRefused("nas.lan in a cron run") {
                GuardedDns(dns("nas.lan" to "192.168.1.77"), egressPolicyFor(mine, pinned).startingAt("nas.lan")).lookup("nas.lan")
            }
        } finally {
            HeadlessConversations.unmark(cron)
        }
        val workflow = ToolInvocationContext(callerAssistantId = "a", isHeadless = true)
        assertTrue(hostIsBlockedLiteral("192.168.1.20", egressPolicyFor(mine, workflow).startingAt("192.168.1.20")))
        assertTrue("no context at all", hostIsBlockedLiteral("192.168.1.20", egressPolicyFor(mine, null).startingAt("192.168.1.20")))
    }

    @Test
    fun telegramOwnerChannelUsesList() {
        val telegram = Uuid.random()
        HeadlessConversations.markOwnerChannel(telegram)
        // His own private chat with the bot (fix round 1, m2: only that one counts).
        me.rerere.rikkahub.data.ai.memory.OwnerDirectChats.mark(telegram)
        try {
            val ctx = ToolInvocationContext(callerConversationId = telegram.toString(), isHeadless = true, isOwnerChannel = true)
            assertFalse(hostIsBlockedLiteral("192.168.1.20", egressPolicyFor(mine, ctx).startingAt("192.168.1.20")))
        } finally {
            HeadlessConversations.unmark(telegram)
        }
        // An in-app chat is present too.
        val chat = ToolInvocationContext(callerConversationId = Uuid.random().toString())
        assertFalse(hostIsBlockedLiteral("192.168.1.20", egressPolicyFor(mine, chat).startingAt("192.168.1.20")))
        assertTrue("an empty list changes nothing", hostIsBlockedLiteral("192.168.1.20", egressPolicyFor(emptyList(), chat).startingAt("192.168.1.20")))
    }

    /**
     * Fix round 1, m1: a turn the app starts itself (the 08:00 room standup, or any turn whose
     * message the app wrote: a scheduled or room-initiated turn) is not one he is present for, in a
     * room he otherwise uses in the app: no My servers, no writes, no keys during it.
     */
    @Test
    fun roomStandupIgnoresMyServers() {
        val room = Uuid.random()
        val ctx = ToolInvocationContext(callerConversationId = room.toString())
        assertTrue("his own turn in the room", me.rerere.rikkahub.data.ai.mcp.control.isInteractiveCaller(ctx))
        HeadlessConversations.beginAppTurn(room)
        try {
            assertFalse(me.rerere.rikkahub.data.ai.mcp.control.isInteractiveCaller(ctx))
            assertTrue(hostIsBlockedLiteral("192.168.1.20", egressPolicyFor(mine, ctx).startingAt("192.168.1.20")))
            // Overlapping app turns: the room stays absent until the last one ends.
            HeadlessConversations.beginAppTurn(room)
            HeadlessConversations.endAppTurn(room)
            assertFalse(me.rerere.rikkahub.data.ai.mcp.control.isInteractiveCaller(ctx))
        } finally {
            HeadlessConversations.endAppTurn(room)
        }
        assertTrue("present again once it ends", me.rerere.rikkahub.data.ai.mcp.control.isInteractiveCaller(ctx))
    }

    @Test
    fun redirectPublicIntoListedRefused() {
        val fromPublic = policy(*mine.toTypedArray()).startingAt("example.com")
        assertRefused("nas.lan after example.com") { GuardedDns(dns("nas.lan" to "192.168.1.77"), fromPublic).lookup("nas.lan") }
        assertTrue(hostIsBlockedLiteral("192.168.1.20", fromPublic))
        // The whole way, with OkHttp following the redirect (through a proxy, so no real DNS runs).
        FakeProxy { line -> if ("93.184.216.34" in line) "302 Location: http://nas.lan/" else "200" }.use { proxy ->
            assertRefused("the redirect hop") { proxy.fetch("http://93.184.216.34/", policy(*mine.toTypedArray())) }
            assertEquals("only the public hop went out", 1, proxy.requests.size)
        }
    }

    @Test
    fun redirectListedToUnlistedPrivateRefused() {
        val fromNas = policy(*mine.toTypedArray()).startingAt("nas.lan")
        assertRefused("router.lan") { GuardedDns(dns("router.lan" to "192.168.1.1"), fromNas).lookup("router.lan") }
        assertTrue(hostIsBlockedLiteral("192.168.1.1", fromNas))
        assertEquals("another listed server is fine", listOf(ip("192.168.1.78")), GuardedDns(dns("nas2.lan" to "192.168.1.78"), fromNas).lookup("nas2.lan"))
        FakeProxy { line ->
            when {
                "//nas.lan/a" in line -> "302 Location: http://router.lan/"
                "//nas.lan/b" in line -> "302 Location: http://nas2.lan/"
                else -> "200"
            }
        }.use { proxy ->
            assertRefused("router.lan after nas.lan") { proxy.fetch("http://nas.lan/a", policy(*mine.toTypedArray())) }
            assertEquals(1, proxy.requests.size)
            assertEquals(200, proxy.fetch("http://nas.lan/b", policy(*mine.toTypedArray())))
            assertEquals(listOf("http://nas.lan/a", "http://nas.lan/b", "http://nas2.lan/"), proxy.requests)
        }
    }

    /** Fix round 1, m5: every hop that reaches a private address must be listed, the first one too. */
    @Test
    fun listedToListedToUnlistedPrivateRefused() {
        FakeProxy { line ->
            when {
                "//nas.lan/a" in line -> "302 Location: http://nas2.lan/b"
                "//nas2.lan/b" in line -> "302 Location: http://router.lan/"
                else -> "200"
            }
        }.use { proxy ->
            assertRefused("router.lan at the end of a listed chain") { proxy.fetch("http://nas.lan/a", policy(*mine.toTypedArray())) }
            assertEquals(listOf("http://nas.lan/a", "http://nas2.lan/b"), proxy.requests)
        }
    }

    /**
     * Fix round 1, m5: an open redirect on a listed server can't bounce the chain through a public
     * page and back into another listed server (the card still read "GET nas.lan").
     */
    @Test
    fun listedToPublicToListedRefused() {
        FakeProxy { line ->
            when {
                "//nas.lan/login" in line -> "302 Location: http://93.184.216.34/next"
                "//93.184.216.34/next" in line -> "302 Location: http://nas2.lan/reboot"
                else -> "200"
            }
        }.use { proxy ->
            assertRefused("nas2.lan after a public hop") { proxy.fetch("http://nas.lan/login", policy(*mine.toTypedArray())) }
            assertEquals(listOf("http://nas.lan/login", "http://93.184.216.34/next"), proxy.requests)
        }
        // Through GuardedDns and the literal check too, once a public hop was seen.
        val chain = policy(*mine.toTypedArray()).startingAt("nas.lan")
        chain.recordHop("nas.lan")
        assertEquals(listOf(ip("192.168.1.78")), GuardedDns(dns("nas2.lan" to "192.168.1.78"), chain).lookup("nas2.lan"))
        chain.recordHop("evil.example")
        assertRefused("nas2.lan") { GuardedDns(dns("nas2.lan" to "192.168.1.78"), chain).lookup("nas2.lan") }
        assertTrue(hostIsBlockedLiteral("192.168.1.20", chain))
        assertFalse("no key over http after it either", chain.isMyServer("nas2.lan"))
        // A direct connection an earlier hop of the call opened is reused without a new lookup
        // (nas.lan, a public page, nas.lan again): the hop is refused on the address it reaches.
        assertRefused("a reused connection to nas.lan") { checkEgressHop("nas.lan", Proxy.Type.DIRECT, ip("192.168.1.30"), chain) }
        val fresh = policy(*mine.toTypedArray()).startingAt("nas.lan")
        checkEgressHop("nas.lan", Proxy.Type.DIRECT, ip("192.168.1.30"), fresh)
        checkEgressHop("example.com", Proxy.Type.DIRECT, ip("93.184.216.34"), EgressPolicy.PUBLIC_ONLY)
        assertRefused("a private address, public-only") { checkEgressHop("box", Proxy.Type.DIRECT, ip("10.0.0.7"), EgressPolicy.PUBLIC_ONLY) }
    }

    @Test
    fun proxiedHopHonoursPolicy() {
        FakeProxy { "200" }.use { proxy ->
            assertEquals(200, proxy.fetch("http://nas.lan/", policy(*mine.toTypedArray())))
            assertEquals(200, proxy.fetch("http://192.168.1.20/", policy(*mine.toTypedArray())))
            assertRefused("an unlisted LAN name") { proxy.fetch("http://router.lan/", policy(*mine.toTypedArray())) }
            assertRefused("a listed name, unattended") { proxy.fetch("http://nas.lan/", policy(*mine.toTypedArray(), interactive = false)) }
            assertRefused("no policy") { proxy.fetch("http://nas.lan/", EgressPolicy.PUBLIC_ONLY) }
            assertEquals(listOf("http://nas.lan/", "http://192.168.1.20/"), proxy.requests)
        }
        // A name the phone resolves itself before the proxy does.
        checkProxiedHost("nas.example.com", dns("nas.example.com" to "192.168.1.5"), policy("nas.example.com").startingAt("nas.example.com"))
        assertRefused("unlisted") { checkProxiedHost("x.example.com", dns("x.example.com" to "192.168.1.5"), policy("nas.example.com").startingAt("x.example.com")) }
    }

    /**
     * A stand-in HTTP proxy: [answer] maps the request line to "200" or "302 Location: <url>". One
     * thread per connection: a refused hop leaves its connection open with nothing sent.
     */
    private class FakeProxy(private val answer: (String) -> String) : AutoCloseable {
        val requests = CopyOnWriteArrayList<String>()
        private val socket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        private val worker = thread(isDaemon = true) {
            while (!socket.isClosed) {
                val conn = runCatching { socket.accept() }.getOrNull() ?: break
                thread(isDaemon = true) { serve(conn) }
            }
        }

        private fun serve(conn: java.net.Socket) {
            runCatching {
                conn.use { c ->
                    val reader = c.getInputStream().bufferedReader()
                    val line = reader.readLine() ?: return@use
                    generateSequence { reader.readLine()?.takeIf { it.isNotEmpty() } }.count()
                    requests += line.split(' ')[1]
                    val reply = answer(line)
                    val head = if (reply.startsWith("302")) {
                        "HTTP/1.1 302 Found\r\nLocation: ${reply.substringAfter("Location: ")}\r\nContent-Length: 0\r\n"
                    } else {
                        "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n"
                    }
                    c.getOutputStream().write("${head}Connection: close\r\n\r\n${if (reply.startsWith("302")) "" else "ok"}".toByteArray())
                    c.getOutputStream().flush()
                }
            }
        }

        fun fetch(url: String, policy: EgressPolicy): Int {
            val host = url.toHttpUrl().host
            val client = OkHttpClient.Builder()
                .proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress(InetAddress.getLoopbackAddress(), socket.localPort)))
                .readTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
                .build()
                .withEgressGuard(policy.startingAt(host))
            return client.newCall(Request.Builder().url(url).build()).execute().use { it.code }
        }

        override fun close() {
            socket.close()
            worker.join(1_000)
        }
    }

    @Test
    fun aStoredListIsCheckedAgainWhenRead() {
        // An old or planted list (a restored backup) passes the same rules as a typed entry.
        val kept = MyServers.entries(listOf("nas.lan", "10.0.0.0/8", "127.0.0.1", "*.com", "192.168.1.0/24", "nas.lan"))
        assertEquals(listOf("nas.lan", "192.168.1.0/24"), kept.map { it.text })
    }

    /**
     * Fix round 1, m10: the settings page shows a stored entry the read check drops (a restored
     * 10.0.0.0/8 looked listed but did nothing) with why it isn't used, never hiding it.
     */
    @Test
    fun droppedStoredEntriesAreShownWithTheirReason() {
        val rows = MyServers.status(listOf("nas.lan", "10.0.0.0/8", "127.0.0.1", "*.com", "192.168.1.0/24"))
        assertEquals(
            listOf(
                "nas.lan" to null,
                "10.0.0.0/8" to MyServerRefusal.TOO_BROAD,
                "127.0.0.1" to MyServerRefusal.NEVER_REACHABLE,
                "*.com" to MyServerRefusal.BROAD_WILDCARD,
                "192.168.1.0/24" to null,
            ),
            rows,
        )
    }
}
