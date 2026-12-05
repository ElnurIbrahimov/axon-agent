package me.rerere.rikkahub.data.ai.mcp

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * deep-10 D2-F3 - the JSON-RPC transport followed redirects. `GuardedDns` protects hostname
 * resolution, but OkHttp follows a 3xx internally and an IP literal in `Location` never
 * consults DNS, so a hostile MCP server could bounce the client into loopback/LAN (or a
 * metadata endpoint) and read the response back. The OAuth discovery client keeps its own
 * same-origin policy; the transport must not follow at all.
 */
class McpTransportRedirectPolicyTest {

    private val source = File("src/main/java/me/rerere/rikkahub/data/ai/mcp/McpManager.kt").readText().replace("\r\n", "\n")

    @Test
    fun `the json-rpc transport refuses redirects`() {
        assertTrue(
            "McpManager's OkHttp client must disable redirects",
            source.contains(".followRedirects(false)"),
        )
        assertTrue(
            "McpManager's OkHttp client must disable SSL redirects",
            source.contains(".followSslRedirects(false)"),
        )
    }

    @Test
    fun `its resolver lets only a configured server's own host answer privately`() {
        // M3 (and fix round 1, m3): a configured server's name he also listed in My servers
        // (homeassistant.lan, a MagicDNS name) connects like its IP did; the rule itself is
        // McpEndpointPolicyTest's mcpConfiguredLanHostnameAllowed / listedMcpNameAllowed /
        // publicMcpNameResolvingPrivateRefused, all run through mcpDns (which also answers a
        // localhost name with loopback without asking DNS: mcpLocalhostNeverAsksDns).
        assertTrue(
            source.contains(
                ".dns(mcpDns(Dns.SYSTEM, { settingsStore.settingsFlow.value.mcpServers }) " +
                    "{ settingsStore.settingsFlow.value.networkSetting.myServers })",
            ),
        )
    }
}
