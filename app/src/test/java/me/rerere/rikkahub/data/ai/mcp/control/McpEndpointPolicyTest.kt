package me.rerere.rikkahub.data.ai.mcp.control

import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.ai.net.GuardedDns
import okhttp3.Dns
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.InetAddress
import java.net.UnknownHostException

class McpEndpointPolicyTest {

    private val server = "https://mcp.example.com/mcp"

    @Test fun `https same-host endpoint accepted`() {
        assertNull(McpEndpointPolicy.validateEndpoint("https://mcp.example.com/register", server))
        assertNull(McpEndpointPolicy.validateEndpoint("https://mcp.example.com/token", server))
    }

    @Test fun `https cross-host public authorization server accepted by design`() {
        assertNull(McpEndpointPolicy.validateEndpoint("https://auth.example.com/token", server))
    }

    @Test fun `empty endpoint rejected`() {
        assertTrue(McpEndpointPolicy.validateEndpoint("", server)!!.startsWith("empty_endpoint"))
        assertTrue(McpEndpointPolicy.validateEndpoint("   ", server)!!.startsWith("empty_endpoint"))
    }

    @Test fun `non-http schemes rejected`() {
        for (bad in listOf(
            "file:///etc/passwd",
            "ftp://example.com/path",
            "data:text/plain,abc",
            "ws://example.com/sse",
        )) {
            assertTrue(bad, McpEndpointPolicy.validateEndpoint(bad, server)!!.startsWith("unsupported_endpoint_scheme"))
        }
    }

    @Test fun `unparseable endpoint rejected`() {
        assertTrue(McpEndpointPolicy.validateEndpoint("http://[", server)!!.startsWith("invalid_endpoint"))
    }

    @Test fun `userinfo rejected`() {
        assertTrue(
            McpEndpointPolicy.validateEndpoint("https://user:pass@mcp.example.com/token", server)!!
                .startsWith("userinfo_endpoint")
        )
    }

    @Test fun `fragment rejected`() {
        assertTrue(
            McpEndpointPolicy.validateEndpoint("https://mcp.example.com/token#frag", server)!!
                .startsWith("fragment_endpoint")
        )
    }

    @Test fun `cleartext cross-host rejected`() {
        assertTrue(
            McpEndpointPolicy.validateEndpoint("http://evil.example.com/token", server)!!
                .startsWith("cleartext_endpoint")
        )
    }

    // ---- M3: the transport's resolver ----------------------------------------------------

    private fun dns(vararg answers: Pair<String, String>) = Dns { host ->
        answers.filter { it.first == host }.map { InetAddress.getByName(it.second) }.ifEmpty { throw UnknownHostException(host) }
    }

    private val configured = listOf<McpServerConfig>(
        McpServerConfig.StreamableHTTPServer(url = "http://HomeAssistant.lan:8123/mcp_server/sse"),
        McpServerConfig.SseTransportServer(url = "http://localhost:8808/sse"),
        McpServerConfig.StreamableHTTPServer(url = "http://mcp.example.com/mcp"),
    )

    /** Fix round 1, m3: a configured name answers privately only when he listed it in My servers. */
    private var myServers = listOf("homeassistant.lan")

    /** What McpManager installs ([mcpDns]), over a stub resolver. */
    private fun resolver(vararg answers: Pair<String, String>, servers: () -> List<McpServerConfig> = { configured }) =
        mcpDns(dns(*answers), servers) { myServers }

    private val loopback = listOf(InetAddress.getByName("127.0.0.1"), InetAddress.getByName("::1"))

    private fun assertRefused(host: String, resolver: Dns) {
        try {
            resolver.lookup(host)
            fail("expected $host to be refused")
        } catch (e: UnknownHostException) {
            assertTrue(e.message, e.message!!.contains("blocked_private_address"))
        }
    }

    @Test fun mcpConfiguredLanHostnameAllowed() {
        val resolver = resolver("homeassistant.lan" to "192.168.1.30", "mcp.example.com" to "93.184.216.34")
        assertEquals(listOf(InetAddress.getByName("192.168.1.30")), resolver.lookup("homeassistant.lan"))
        assertEquals("a public answer needs nothing", listOf(InetAddress.getByName("93.184.216.34")), resolver.lookup("mcp.example.com"))
        // MCP tools still never run unattended.
        assertFalse(me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults.allowedUnattended("mcp__ha__turn_on"))
    }

    @Test fun mcpOtherLanHostnameRefused() {
        // router.lan: not his MCP server; homeassistant.lan: a metadata answer; auth.example.com: an
        // OAuth host a server names, not a configured server.
        val resolver = resolver("router.lan" to "192.168.1.1", "homeassistant.lan" to "169.254.169.254", "auth.example.com" to "10.0.0.5")
        for (host in listOf("router.lan", "homeassistant.lan", "auth.example.com")) assertRefused(host, resolver)
        // A server he removes is refused again at once: the list is read on every lookup.
        assertRefused("homeassistant.lan", resolver("homeassistant.lan" to "192.168.1.30", servers = { emptyList() }))
    }

    @Test fun publicMcpNameResolvingPrivateRefused() {
        // A configured public name that rebinds to his LAN or loopback after he approved it.
        val resolver = resolver("mcp.example.com" to "192.168.1.5")
        assertRefused("mcp.example.com", resolver)
    }

    @Test fun mcpLocalhostConfiguredConnects() {
        // An MCP server in Termux on the phone, configured as http://localhost:PORT before the
        // upgrade: its own name may answer with loopback.
        val servers = configured + McpServerConfig.StreamableHTTPServer(url = "http://tools.localhost:9000/mcp")
        val resolver = resolver("localhost" to "127.0.0.1", "tools.localhost" to "::1", servers = { servers })
        assertEquals(loopback, resolver.lookup("localhost"))
        assertEquals(loopback, resolver.lookup("tools.localhost"))
        // A server on his phone is one of his own: YOLO's tripwire asks for its tools after outside text.
        val local = McpServerConfig.SseTransportServer(url = "http://localhost:8808/sse")
        assertTrue(privateMcpToolPrefixes(listOf(local), emptyList()).isNotEmpty())
    }

    @Test fun mcpLocalhostNeverReachesLan() {
        // Loopback only: whatever a resolver would answer for a localhost name (his LAN, metadata,
        // "any"), the MCP transport dials loopback.
        for (answer in listOf("192.168.1.5", "10.0.0.2", "169.254.169.254", "0.0.0.0")) {
            assertEquals(answer, loopback, resolver("localhost" to answer).lookup("localhost"))
        }
        // Only the configured server's own name: another *.localhost is not his MCP server.
        assertRefused("other.localhost", resolver("other.localhost" to "127.0.0.1"))
        // And it is the MCP transport's rule alone: a tool fetch still never resolves to loopback.
        try {
            GuardedDns(dns("localhost" to "127.0.0.1"), me.rerere.rikkahub.data.ai.net.EgressPolicy.PUBLIC_ONLY).lookup("localhost")
            fail("web_fetch must not reach loopback")
        } catch (e: UnknownHostException) {
            assertTrue(e.message!!.contains("blocked_private_address"))
        }
    }

    @Test fun mcpLocalhostNeverAsksDns() {
        // Android answers "localhost" from its hosts file, but a *.localhost name goes to the
        // network's DNS: on a hostile Wi-Fi tools.localhost answered 203.0.113.5, and the MCP
        // client sent his tool calls there in plain http.
        val asked = mutableListOf<String>()
        val hostile = Dns { host -> asked += host; listOf(InetAddress.getByName("203.0.113.5")) }
        val servers = configured + McpServerConfig.StreamableHTTPServer(url = "http://tools.localhost:9000/mcp")
        val mcp = mcpDns(hostile, { servers }) { myServers }
        assertEquals(loopback, mcp.lookup("tools.localhost"))
        assertEquals(loopback, mcp.lookup("LOCALHOST."))
        assertTrue("no DNS question for a localhost name: $asked", asked.isEmpty())
        // Another *.localhost is not his server: loopback is refused for it, still without asking.
        assertRefused("other.localhost", mcp)
        assertTrue(asked.isEmpty())
        // Every other name resolves as before.
        assertEquals(listOf(InetAddress.getByName("203.0.113.5")), mcp.lookup("mcp.example.com"))
    }

    @Test fun listedMcpNameAllowed() {
        myServers = listOf("homeassistant.lan", "mcp.example.com")
        val resolver = resolver("homeassistant.lan" to "192.168.1.30", "mcp.example.com" to "10.0.0.5")
        assertEquals(listOf(InetAddress.getByName("192.168.1.30")), resolver.lookup("homeassistant.lan"))
        assertEquals(listOf(InetAddress.getByName("10.0.0.5")), resolver.lookup("mcp.example.com"))
        // Never loopback by name, even when listed.
        assertRefused("homeassistant.lan", resolver("homeassistant.lan" to "127.0.0.1"))
        myServers = emptyList()
        assertRefused("homeassistant.lan", resolver("homeassistant.lan" to "192.168.1.30"))
    }

    @Test fun `cleartext same-origin allowed`() {
        val srv = "http://mcp.example.com/mcp"
        assertNull(McpEndpointPolicy.validateEndpoint("http://mcp.example.com/token", srv))
    }

    @Test fun `private literals not matching the server are rejected`() {
        for (bad in listOf(
            "http://169.254.169.254/latest/meta-data",
            "http://127.0.0.1:9000/token",
            "https://10.0.0.5/token",
            "http://192.168.1.20/token",
            "http://[fd00::1]/token",
        )) {
            assertTrue(bad, McpEndpointPolicy.validateEndpoint(bad, server)!!.startsWith("private_endpoint"))
        }
    }

    @Test fun `self-hosted loopback server keeps its own endpoints`() {
        val srv = "http://127.0.0.1:3000/mcp"
        assertNull(McpEndpointPolicy.validateEndpoint("http://127.0.0.1:3000/register", srv))
        assertNull(McpEndpointPolicy.validateEndpoint("http://127.0.0.1:3000/token", srv))
        assertNull(McpEndpointPolicy.validateEndpoint("http://127.0.0.1:3000/oauth/authorize", srv))
    }

    @Test fun `loopback port mismatch rejected`() {
        val srv = "http://127.0.0.1:3000/mcp"
        assertTrue(
            McpEndpointPolicy.validateEndpoint("http://127.0.0.1:4000/token", srv)!!
                .startsWith("private_endpoint")
        )
    }

    @Test fun `localhost hostname variants handled`() {
        val srv = "http://localhost:3000/mcp"
        assertNull(McpEndpointPolicy.validateEndpoint("http://localhost:3000/register", srv))
        assertTrue(
            McpEndpointPolicy.validateEndpoint("http://localhost:4000/register", srv)!!
                .startsWith("private_endpoint")
        )
    }

    @Test fun `default ports compare equal`() {
        assertNull(McpEndpointPolicy.validateEndpoint("https://mcp.example.com:443/token", server))
        assertNull(McpEndpointPolicy.validateEndpoint("https://mcp.example.com/token", "https://mcp.example.com:443/mcp"))
    }

    @Test fun `blank server url means strict mode`() {
        assertTrue(
            McpEndpointPolicy.validateEndpoint("http://mcp.example.com/token", "")!!
                .startsWith("cleartext_endpoint")
        )
        assertNull(McpEndpointPolicy.validateEndpoint("https://mcp.example.com/token", ""))
    }
}
