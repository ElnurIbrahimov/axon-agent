package me.rerere.rikkahub.web

import io.ktor.http.HttpMethod
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Regression coverage for the per-request web auth gate.
 *
 * Security round: the gate always requires a valid token. The old `!enabled -> PASS`
 * bypass (the upstream default) let the server answer anonymous callers - any co-resident
 * app could drive the agent while it ran. A blank password can never pass; provisioning
 * ([ensureWebAuthConfigured]) guarantees one exists before the server starts.
 * [decideWebAuth] is the pure core the request interceptor calls on every request.
 */
class WebAuthGateTest {

    private val accept: (String) -> Boolean = { true }
    private val reject: (String) -> Boolean = { false }

    @Test
    fun `a blank password denies with the no-password decision even with a token`() {
        assertEquals(
            WebAuthDecision.DENY_NO_PASSWORD,
            decideWebAuth(password = "", token = "anything", verifyToken = accept),
        )
        assertEquals(
            WebAuthDecision.DENY_NO_PASSWORD,
            decideWebAuth(password = "", token = null, verifyToken = reject),
        )
    }

    @Test
    fun `a configured server without a token is unauthorized`() {
        assertEquals(
            WebAuthDecision.DENY_UNAUTHORIZED,
            decideWebAuth(password = "hunter2", token = null, verifyToken = accept),
        )
    }

    @Test
    fun `an invalid token is unauthorized`() {
        assertEquals(
            WebAuthDecision.DENY_UNAUTHORIZED,
            decideWebAuth(password = "hunter2", token = "bad", verifyToken = reject),
        )
    }

    @Test
    fun `a valid token passes`() {
        assertEquals(
            WebAuthDecision.PASS,
            decideWebAuth(password = "hunter2", token = "good", verifyToken = accept),
        )
    }

    @Test
    fun `both bootstrap paths are ungated while every other api path is gated`() {
        // Audit 2026-10-18 P0.6.3 - /api/auth/pair is the pairing-code bootstrap, gated by
        // the phone-displayed single-use code rather than a token.
        assertEquals(false, isWebAuthGatedPath("/api/auth/token"))
        assertEquals(false, isWebAuthGatedPath("/api/auth/pair"))
        assertEquals(false, isWebAuthGatedPath("/api/ai-icon/x"))
        assertEquals(false, isWebAuthGatedPath("/"))
        assertEquals(true, isWebAuthGatedPath("/api/conversations"))
        assertEquals(true, isWebAuthGatedPath("/api/auth/sessions"))
    }

    @Test
    fun `the session cookie is accepted for reads only`() {
        // Security round - the cookie is a read credential; mutations must present the
        // bearer header (a cross-site form cannot set it).
        assertEquals("t", cookieTokenForMethod(HttpMethod.Get, "t"))
        assertEquals("t", cookieTokenForMethod(HttpMethod.Head, "t"))
        assertNull(cookieTokenForMethod(HttpMethod.Post, "t"))
        assertNull(cookieTokenForMethod(HttpMethod.Delete, "t"))
        assertNull(cookieTokenForMethod(HttpMethod.Put, "t"))
    }

    @Test
    fun `the session cookie opens media only, not chats or settings`() {
        // R8.6: a cookie the browser attaches on its own read every GET route.
        assertEquals("t", cookieTokenFor(HttpMethod.Get, "/api/files/path/upload/a.png", "t"))
        assertEquals("t", cookieTokenFor(HttpMethod.Get, "/api/assets/emoji/x.svg", "t"))
        assertNull(cookieTokenFor(HttpMethod.Get, "/api/conversations", "t"))
        assertNull(cookieTokenFor(HttpMethod.Get, "/api/settings", "t"))
        assertNull(cookieTokenFor(HttpMethod.Get, "/api/events", "t"))
        assertNull(cookieTokenFor(HttpMethod.Get, "//api/%66iles/../conversations", "t"))
        assertNull(cookieTokenFor(HttpMethod.Post, "/api/files/upload", "t"))
    }
}
