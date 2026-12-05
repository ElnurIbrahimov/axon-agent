package me.rerere.rikkahub.data.ai.mcp

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkahub.data.ai.mcp.control.McpApprovalRenderer
import me.rerere.rikkahub.data.ai.mcp.control.isCredentialHeaderName
import me.rerere.rikkahub.data.ai.mcp.control.isUnattendedCaller
import me.rerere.rikkahub.data.ai.mcp.control.scopeCredentialsToHost
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** How an MCP server's credentials are kept, dropped, shown and refreshed. */
class McpCredentialHandlingTest {

    private val oauth = McpOAuthState(
        enabled = true,
        clientId = "client",
        tokenEndpoint = "https://auth.example.com/token",
        accessToken = "old-access",
        refreshToken = "refresh-1",
    )

    @Test
    fun `an https to http downgrade on the same host drops the credentials`() {
        // The bearer token would otherwise travel in cleartext to the same host.
        val scoped = scopeCredentialsToHost(
            oldUrl = "https://mcp.example.com/sse",
            newUrl = "http://mcp.example.com/sse",
            headers = listOf("Authorization" to "Bearer t"),
            oauth = oauth,
        )
        assertTrue(scoped.cleared)
        assertTrue(scoped.headers.isEmpty())
    }

    @Test
    fun `vendor credential headers are recognised`() {
        // Narrower than McpHeaderRedactor, so these survived a host change.
        listOf("X-Subscription-Key", "Ocp-Apim-Subscription-Key", "X-Auth", "X-Access-Key")
            .forEach { assertTrue(it, isCredentialHeaderName(it)) }
        assertFalse(isCredentialHeaderName("Accept"))
    }

    @Test
    fun `an update that omits headers says they are kept`() {
        // The card said "Headers: (none)" while the stored headers were kept and sent.
        val card = McpApprovalRenderer.render(
            "mcp_update",
            buildJsonObject {
                put("id", "s1")
                put("name", "home")
                put("url", "https://mcp.example.com/sse")
            },
        )!!
        assertTrue(card, card.contains("unchanged", ignoreCase = true))
        assertFalse(card, card.contains("(none)"))
    }

    @Test
    fun `a 401 with a refresh token tries the refresh before asking for re-authorization`() {
        // A server that never sent expires_in stores expiresAt = 0, which read as "never
        // expires": the refresh token was never used and a 401 went straight to a manual login.
        val unauthorized = IllegalStateException("HTTP 401 Unauthorized")
        assertTrue(shouldRefreshAfterUnauthorized(oauth, unauthorized))
        assertFalse(shouldRefreshAfterUnauthorized(oauth.copy(refreshToken = null), unauthorized))
        assertFalse(shouldRefreshAfterUnauthorized(oauth, IllegalStateException("connection reset")))
    }

    @Test
    fun `only a run with no approval channel counts as unattended`() {
        val cron = kotlin.uuid.Uuid.random()
        val telegram = kotlin.uuid.Uuid.random()
        val autoApprove = setOf(cron)
        assertTrue(isUnattendedCaller(cron.toString()) { it in autoApprove })
        // Telegram has its own approval channel: it is not unattended, whatever else is running.
        assertFalse(isUnattendedCaller(telegram.toString()) { it in autoApprove })
        // No conversation at all: fail closed.
        assertTrue(isUnattendedCaller(null) { it in autoApprove })
    }
}
