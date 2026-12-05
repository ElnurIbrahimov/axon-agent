package me.rerere.rikkahub.data.ai.mcp.control

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit 2026-10-18 P1.5.6 - unattended (headless) MCP calls must not reach the phone's
 * private network or cloud metadata endpoints, while interactive calls keep the expected
 * Termux/LAN workflow. MCP results are already marked untrusted at the tool-result choke
 * point (P0.2.2); that contract is pinned here too.
 */
class McpUrlGuardHeadlessTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists() || File(dir, "settings.gradle").exists()) {
                return File(dir, relative)
            }
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    @Test
    fun `headless MCP rejects private LAN link-local and CGNAT literals`() {
        listOf(
            "10.0.2.2",
            "192.168.1.10",
            "172.16.5.4",
            "169.254.169.254",
            "100.64.1.1",
            "0.0.0.0",
            "[::1]",
            "[fc00::1]",
            "[fe80::1]",
        ).forEach { host ->
            val result = McpUrlGuard.check("http://$host:8080/mcp", headless = true)
            assertTrue("$host must be rejected unattended, got $result", result is McpUrlGuard.Result.Reject)
        }
    }

    @Test
    fun `headless MCP rejects metadata hostnames and loopback names`() {
        listOf("metadata.google.internal", "instance-data", "metadata.azure.com", "localhost", "localhost.").forEach { host ->
            val result = McpUrlGuard.check("https://$host/mcp", headless = true)
            assertTrue("$host must be rejected unattended, got $result", result is McpUrlGuard.Result.Reject)
        }
    }

    @Test
    fun `interactive MCP keeps the LAN and metadata are rejected only when headless`() {
        // Termux + mcp-proxy on the phone itself is the expected interactive workflow.
        assertTrue(McpUrlGuard.check("http://127.0.0.1:8080/mcp", headless = false) is McpUrlGuard.Result.Ok)
        assertTrue(McpUrlGuard.check("http://192.168.1.10:8080/mcp", headless = false) is McpUrlGuard.Result.Ok)
        // A public endpoint is valid in both contexts.
        assertTrue(McpUrlGuard.check("https://mcp.example.com/mcp", headless = true) is McpUrlGuard.Result.Ok)
        assertTrue(McpUrlGuard.check("https://mcp.example.com/mcp", headless = false) is McpUrlGuard.Result.Ok)
    }

    @Test
    fun `non-http schemes stay rejected in every context`() {
        assertEquals(
            "unsupported_url_scheme",
            (McpUrlGuard.check("file:///etc/passwd", headless = true) as McpUrlGuard.Result.Reject).error,
        )
        assertEquals(
            "unsupported_url_scheme",
            (McpUrlGuard.check("file:///etc/passwd", headless = false) as McpUrlGuard.Result.Reject).error,
        )
    }

    @Test
    fun `MCP results are marked untrusted before the model sees them`() {
        val provenance = repoFile(
            "app/src/main/java/me/rerere/rikkahub/data/ai/tools/ToolResultProvenance.kt",
        ).readText().replace("\r\n", "\n")
        assertTrue("mcp__* results carry a provenance header", provenance.contains("\"mcp__\""))
        val guard = repoFile(
            "app/src/main/java/me/rerere/rikkahub/data/ai/mcp/control/McpUrlGuard.kt",
        ).readText().replace("\r\n", "\n")
        assertTrue("headless metadata rejection is wired", guard.contains("metadata_host_in_headless_context"))
        assertTrue("headless private-network rejection is wired", guard.contains("private_network_in_headless_context"))
    }
}
