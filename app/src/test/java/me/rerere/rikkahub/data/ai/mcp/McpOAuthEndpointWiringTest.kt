package me.rerere.rikkahub.data.ai.mcp

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-scan pins for the ten-lens L05-01 endpoint-policy wiring. :app has no MockWebServer
 * and unit tests must not execute android.util.Log paths, so the *logic* is behavior-tested
 * (McpEndpointPolicyTest, McpRedirectPolicyTest) and the *wiring* is pinned here - the repo's
 * established seam for network code.
 */
class McpOAuthEndpointWiringTest {

    private fun src(path: String): String = File(path).readText().replace("\r\n", "\n")

    @Test fun `discovery client validates candidates and routes redirects through the policy`() {
        val text = src("src/main/java/me/rerere/rikkahub/data/ai/mcp/McpOAuthDiscoveryClient.kt")
        assertTrue(
            "protected-resource candidate filter missing",
            text.contains("Refusing protected-resource candidate"),
        )
        assertTrue(
            "authorization-server candidate filter missing",
            text.contains("Refusing authorization-server candidate"),
        )
        assertTrue(
            "redirect policy not wired into executeRaw",
            text.contains("McpRedirectPolicy.decide("),
        )
        assertTrue(
            "transport must not auto-follow redirects",
            text.contains(".followRedirects(false)"),
        )
    }

    @Test fun `coordinator validates endpoints before exchange, registration, and refresh`() {
        val text = src("src/main/java/me/rerere/rikkahub/data/ai/mcp/McpOAuthCoordinator.kt")
        assertTrue(
            "authorization endpoint not validated",
            text.contains("McpEndpointPolicy.validateEndpoint(authorizationEndpoint, serverUrl)"),
        )
        assertTrue(
            "token endpoint not validated before exchange",
            text.contains("McpEndpointPolicy.validateEndpoint(tokenEndpoint, serverUrl)"),
        )
        assertTrue(
            "persisted token endpoint not re-validated on refresh",
            text.contains("McpEndpointPolicy.validateEndpoint(tokenEndpoint, config.serverUrl)"),
        )
        assertTrue(
            "registration endpoint not validated",
            text.contains("McpEndpointPolicy.validateEndpoint(registrationEndpoint, serverUrl)"),
        )
    }

    @Test fun `oauth client credential posts use the redirect-free client`() {
        val text = src("../oauth/src/main/java/me/rerere/oauth/OAuthHttpClient.kt")
        assertTrue("post client missing", text.contains("private val postClient: OkHttpClient"))
        assertTrue("redirects not disabled on post client", text.contains(".followRedirects(false)"))
        assertTrue(
            "registration POST not routed through post client",
            text.contains("execute(httpRequest, postClient)"),
        )
        assertTrue(
            "token POST not routed through post client",
            text.contains("execute(request, postClient)"),
        )
    }
}
