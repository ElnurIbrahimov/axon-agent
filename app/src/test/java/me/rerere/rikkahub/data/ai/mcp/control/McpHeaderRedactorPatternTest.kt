package me.rerere.rikkahub.data.ai.mcp.control

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 6.6 - header sensitivity is pattern-based (credential-segment matching plus the
 * shared SecretRedaction matcher), not the old nine-name enumeration. Pins the schemes
 * the round-2 audit found leaking: X-Goog-Api-Key, PRIVATE-TOKEN, X-Auth.
 */
class McpHeaderRedactorPatternTest {

    @Test
    fun `vendor and auth-scheme headers are sensitive`() {
        listOf(
            "X-Goog-Api-Key",
            "PRIVATE-TOKEN",
            "X-Auth",
            "X-Auth-Token",
            "Authorization",
            "Proxy-Authorization",
            "X-Hub-Signature",
            "X-Api-Key",
            "Cookie",
            "Set-Cookie",
        ).forEach { name ->
            assertTrue("$name must be sensitive", McpHeaderRedactor.isSensitive(name))
        }
    }

    @Test
    fun `benign headers stay visible`() {
        listOf(
            "Content-Type",
            "Accept",
            "Accept-Encoding",
            "User-Agent",
            "X-Request-Id",
            "If-None-Match",
            "Host",
            "Connection",
        ).forEach { name ->
            assertFalse("$name must NOT be sensitive", McpHeaderRedactor.isSensitive(name))
        }
    }

    @Test
    fun `redaction keeps last4 for long values only`() {
        assertEquals("\u2026cdef", McpHeaderRedactor.redactHeaderValue("X-Goog-Api-Key", "abcdef"))
        assertEquals("\u2026", McpHeaderRedactor.redactHeaderValue("PRIVATE-TOKEN", "abc"))
        assertEquals(
            "application/json",
            McpHeaderRedactor.redactHeaderValue("Content-Type", "application/json"),
        )
    }
}
