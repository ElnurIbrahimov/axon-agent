package me.rerere.rikkahub.web

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * deep-20 C02 - the auth interceptor binds to the APPLICATION pipeline, so it sees every
 * request; only API paths may be gated. Gating "/" (the SPA) 401'd the login page itself
 * and made the browser UI unbootstrappable for any client without a pre-existing cookie.
 */
class WebAuthPathScopeTest {

    @Test
    fun `spa and static assets are not gated`() {
        assertFalse(isWebAuthGatedPath("/"))
        assertFalse(isWebAuthGatedPath("/index.html"))
        assertFalse(isWebAuthGatedPath("/assets/index-abc123.js"))
        assertFalse(isWebAuthGatedPath("/manifest.webmanifest"))
        assertFalse(isWebAuthGatedPath("/sw.js"))
        assertFalse(isWebAuthGatedPath("/favicon.ico"))
    }

    @Test
    fun `the preview page and the bundled mermaid load before sign-in`() {
        // The workbench frames /preview.html and that page loads Mermaid from the phone; both are
        // fixed files with no user data, like the SPA itself.
        assertFalse(isWebAuthGatedPath("/preview.html"))
        assertFalse(isWebAuthGatedPath(MERMAID_VENDOR_PATH))
        assertFalse(isWebAuthGatedPath("/vendor/mermaid.min.js"))
    }

    @Test
    fun `auth bootstrap paths stay open`() {
        assertFalse(isWebAuthGatedPath("/api/auth/token"))
        assertFalse(isWebAuthGatedPath("/api/ai-icon/123"))
    }

    @Test
    fun `api paths are gated`() {
        assertTrue(isWebAuthGatedPath("/api/conversations"))
        assertTrue(isWebAuthGatedPath("/api/auth/revoke"))
        assertTrue(isWebAuthGatedPath("/api/settings"))
        assertTrue(isWebAuthGatedPath("/api/files/x/y.png"))
    }

    @Test
    fun `bare api root and lookalikes are not gated`() {
        assertFalse(isWebAuthGatedPath("/api"))
        assertFalse(isWebAuthGatedPath("/apix/conversations"))
    }
}
