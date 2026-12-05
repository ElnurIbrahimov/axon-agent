package me.rerere.rikkahub.data.ai.mcp

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class McpRedirectPolicyTest {

    private val current = "https://mcp.example.com/.well-known/oauth-protected-resource".toHttpUrl()

    @Test fun `non-redirect passes through`() {
        assertEquals(
            McpRedirectPolicy.Decision.NotARedirect,
            McpRedirectPolicy.decide(current, 200, null, hops = 0),
        )
        assertEquals(
            McpRedirectPolicy.Decision.NotARedirect,
            McpRedirectPolicy.decide(current, 304, null, hops = 0),
        )
    }

    @Test fun `same-origin absolute redirect followed`() {
        val decision = McpRedirectPolicy.decide(current, 302, "https://mcp.example.com/real", hops = 0)
        assertTrue(decision is McpRedirectPolicy.Decision.Follow)
        assertEquals(
            "https://mcp.example.com/real",
            (decision as McpRedirectPolicy.Decision.Follow).target.toString(),
        )
    }

    @Test fun `same-origin relative redirect followed`() {
        val decision = McpRedirectPolicy.decide(current, 301, "/moved", hops = 0)
        assertTrue(decision is McpRedirectPolicy.Decision.Follow)
        assertEquals(
            "https://mcp.example.com/moved",
            (decision as McpRedirectPolicy.Decision.Follow).target.toString(),
        )
    }

    @Test fun `cross-host redirect refused`() {
        val decision = McpRedirectPolicy.decide(current, 302, "https://evil.example.com/stolen", hops = 0)
        assertTrue(decision is McpRedirectPolicy.Decision.Refuse)
    }

    @Test fun `scheme downgrade refused`() {
        val decision = McpRedirectPolicy.decide(current, 302, "http://mcp.example.com/down", hops = 0)
        assertTrue(decision is McpRedirectPolicy.Decision.Refuse)
    }

    @Test fun `port change refused`() {
        val decision = McpRedirectPolicy.decide(current, 302, "https://mcp.example.com:8443/x", hops = 0)
        assertTrue(decision is McpRedirectPolicy.Decision.Refuse)
    }

    @Test fun `hop cap enforced`() {
        val decision = McpRedirectPolicy.decide(current, 302, "https://mcp.example.com/x", hops = 3, maxHops = 3)
        assertTrue(decision is McpRedirectPolicy.Decision.Refuse)
    }

    @Test fun `unresolvable target refused`() {
        val decision = McpRedirectPolicy.decide(current, 302, "http://[", hops = 0)
        assertTrue(decision is McpRedirectPolicy.Decision.Refuse)
    }
}
