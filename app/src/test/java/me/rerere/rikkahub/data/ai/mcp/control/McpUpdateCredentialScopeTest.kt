package me.rerere.rikkahub.data.ai.mcp.control

import me.rerere.rikkahub.data.ai.mcp.McpOAuthState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-10-22 ten-lens L03-2 - `mcp_update` used to keep the stored OAuth state and the stored
 * header list while taking a model-chosen `url`, so one approved URL edit shipped the bearer
 * token to whatever host the URL named. Credentials belong to an authority.
 */
class McpUpdateCredentialScopeTest {

    private val headers = listOf(
        "Authorization" to "Bearer secret-token",
        "x-api-key" to "sk-live",
        "X-Custom-Client" to "rikkahub",
        "Accept" to "application/json",
    )

    private fun oauth() = McpOAuthState(
        enabled = true,
        accessToken = "access",
        refreshToken = "refresh",
        expiresAt = 0L,
    )

    @Test
    fun `same host keeps credentials`() {
        val scoped = scopeCredentialsToHost(
            oldUrl = "https://mcp.example.com/sse",
            newUrl = "https://mcp.example.com/v2/sse",
            headers = headers,
            oauth = oauth(),
        )
        assertFalse(scoped.cleared)
        assertEquals(headers, scoped.headers)
        assertTrue(scoped.oauth != null)
    }

    @Test
    fun `host change drops credential headers and oauth`() {
        val scoped = scopeCredentialsToHost(
            oldUrl = "https://mcp.example.com/sse",
            newUrl = "https://attacker.example.net/sse",
            headers = headers,
            oauth = oauth(),
        )
        assertTrue(scoped.cleared)
        assertNull(scoped.oauth)
        assertEquals(listOf("X-Custom-Client" to "rikkahub", "Accept" to "application/json"), scoped.headers)
    }

    @Test
    fun `port-only change is not a host change`() {
        val scoped = scopeCredentialsToHost(
            oldUrl = "https://mcp.example.com:8443/sse",
            newUrl = "https://mcp.example.com:9443/sse",
            headers = headers,
            oauth = oauth(),
        )
        assertFalse(scoped.cleared)
    }

    @Test
    fun `case-insensitive hosts are the same authority`() {
        val scoped = scopeCredentialsToHost(
            oldUrl = "https://MCP.Example.COM/sse",
            newUrl = "https://mcp.example.com/sse",
            headers = headers,
            oauth = null,
        )
        assertFalse(scoped.cleared)
    }

    @Test
    fun `unparseable url keeps the stored credentials`() {
        // Nothing to compare against: refuse to clear silently, but the URL guard rejects a
        // url it cannot parse before this point, so this is only a safety net.
        val scoped = scopeCredentialsToHost(
            oldUrl = "not a url",
            newUrl = "https://mcp.example.com/sse",
            headers = headers,
            oauth = oauth(),
        )
        assertFalse(scoped.cleared)
    }

    @Test
    fun `credential header names are recognised by shape`() {
        assertTrue(isCredentialHeaderName("Authorization"))
        assertTrue(isCredentialHeaderName("x-goog-api-key"))
        assertTrue(isCredentialHeaderName("X-Service-Token"))
        assertTrue(isCredentialHeaderName("client-secret"))
        assertFalse(isCredentialHeaderName("Accept"))
        assertFalse(isCredentialHeaderName("X-Custom-Client"))
    }
}
