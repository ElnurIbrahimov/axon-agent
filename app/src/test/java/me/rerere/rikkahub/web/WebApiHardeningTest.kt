package me.rerere.rikkahub.web

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase-3 web auth hardening: 24h token lifetime, revoke-by-salt-rotation, and the login
 * throttle math. Pure functions with an injected clock / temp dir.
 */
class WebApiHardeningTest {

    @Test
    fun `token lifetime is capped at 24 hours`() {
        assertEquals(24L * 60 * 60 * 1000, WEB_JWT_TTL_MILLIS)
    }

    @Test
    fun `a fresh token verifies and an expired token does not`() {
        // Wall-clock based: the verifier checks exp against the real clock, so a
        // hard-coded past timestamp would be "expired" regardless of its TTL.
        val now = System.currentTimeMillis()
        val (fresh, expiresAt) = buildWebJwt("secret", issuedAtMillis = now)
        assertEquals(now + WEB_JWT_TTL_MILLIS, expiresAt)
        assertTrue(verifyWebJwt("secret", fresh))

        // Built 25 hours ago with the 24h TTL -> already expired.
        val (stale, _) = buildWebJwt("secret", issuedAtMillis = now - 25L * 60 * 60 * 1000)
        assertFalse(verifyWebJwt("secret", stale))
    }

    @Test
    fun `revoking rotates the salt so old tokens stop verifying`() {
        val dir = File(System.getProperty("java.io.tmpdir"), "rikkahub-salt-test-${System.nanoTime()}")
        assertTrue(dir.mkdirs())
        try {
            val oldSecret = effectiveWebAuthSecret("pw", dir)
            val (token, _) = buildWebJwt(oldSecret)
            assertTrue(verifyWebJwt(effectiveWebAuthSecret("pw", dir), token))

            rotateWebAuthSalt(dir)

            val newSecret = effectiveWebAuthSecret("pw", dir)
            assertTrue("salt must change the secret", oldSecret != newSecret)
            assertFalse("pre-revoke token must stop verifying", verifyWebJwt(newSecret, token))
            // Fresh tokens minted after the rotation verify again.
            val (fresh, _) = buildWebJwt(newSecret)
            assertTrue(verifyWebJwt(effectiveWebAuthSecret("pw", dir), fresh))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `no salt file means the password alone is the secret`() {
        val dir = File(System.getProperty("java.io.tmpdir"), "rikkahub-salt-test-none-${System.nanoTime()}")
        assertTrue(dir.mkdirs())
        try {
            assertNull(loadWebAuthSalt(dir))
            assertEquals("pw", effectiveWebAuthSecret("pw", dir))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a started server signs with a salted key, and keeps the salt across restarts`() {
        // Until the first "revoke all" no salt existed, so the signing key was SHA-256(password):
        // a token sniffed off plain-HTTP LAN traffic let the password be cracked offline. The
        // server now creates the salt when it starts, once.
        val dir = File(System.getProperty("java.io.tmpdir"), "rikkahub-salt-test-start-${System.nanoTime()}")
        assertTrue(dir.mkdirs())
        try {
            ensureWebAuthSalt(dir)
            val salt = loadWebAuthSalt(dir)
            assertTrue("the started server has a salt", salt != null)
            assertTrue(effectiveWebAuthSecret("pw", dir) != "pw")
            ensureWebAuthSalt(dir)
            assertEquals("a restart keeps the salt, so tokens survive it", salt, loadWebAuthSalt(dir))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `login throttle allows two failures then backs off exponentially up to 60s`() {
        val throttle = LoginThrottle()
        val t0 = 1_700_000_000_000L
        assertNull("first attempt is free", throttle.retryAfterMillis("ip", t0))
        throttle.recordFailure("ip", t0)
        assertNull("first failure - still free", throttle.retryAfterMillis("ip", t0))
        throttle.recordFailure("ip", t0)
        assertNull("second failure - still free", throttle.retryAfterMillis("ip", t0))
        throttle.recordFailure("ip", t0)
        assertEquals("third failure starts a 1s pause", 1_000L, throttle.retryAfterMillis("ip", t0))
        throttle.recordFailure("ip", t0 + 1_000)
        assertEquals("fourth failure - 2s", 2_000L, throttle.retryAfterMillis("ip", t0 + 1_000))
        // cap
        repeat(20) { throttle.recordFailure("ip", t0) }
        assertEquals("backoff is capped at 60s", 60_000L, throttle.retryAfterMillis("ip", t0))
        // success clears
        throttle.recordSuccess("ip")
        assertNull(throttle.retryAfterMillis("ip", t0))
    }

    @Test
    fun `cookie header parsing picks the right value`() {
        assertEquals("abc", parseCookieHeaderValue("rikkahub_web_token=abc", "rikkahub_web_token"))
        assertEquals("abc", parseCookieHeaderValue("a=1; rikkahub_web_token=abc; b=2", "rikkahub_web_token"))
        assertEquals("abc", parseCookieHeaderValue(" rikkahub_web_token=abc ; x=y", "rikkahub_web_token"))
        assertNull(parseCookieHeaderValue(null, "rikkahub_web_token"))
        assertNull(parseCookieHeaderValue("", "rikkahub_web_token"))
        assertNull(parseCookieHeaderValue("other=1", "rikkahub_web_token"))
        assertNull(parseCookieHeaderValue("rikkahub_web_token=", "rikkahub_web_token"))
    }

    @Test
    fun `revoke endpoint rotates the salt and expires the session cookie`() {
        // Audit 2026-10-18 P0.6.1 - logout used to be client-only: the local bearer token
        // was dropped while the server-issued HttpOnly cookie kept authorizing GET/media
        // requests for the rest of its 24h TTL. The server must invalidate BOTH: rotate the
        // token salt (every outstanding JWT stops verifying) AND send Max-Age=0 for the
        // cookie. The web-ui calls this endpoint from its Sign out button.
        val module = File("src/main/java/me/rerere/rikkahub/web/WebApiModule.kt").readText().replace("\r\n", "\n")
        val revokeBody = module.substringAfter("post(\"/auth/revoke\")").substringBefore("aiIconRoutes")
        assertTrue("revoke must rotate the auth salt", revokeBody.contains("rotateWebAuthSalt"))
        assertTrue(
            "revoke must expire the HttpOnly cookie",
            revokeBody.contains("Max-Age=0") && revokeBody.contains("WEB_ACCESS_COOKIE_NAME"),
        )
        // P0.6.2 - the same global revoke drops every named session, and per-session
        // revoke/list endpoints exist for the settings screen.
        assertTrue("global revoke also drops sessions", revokeBody.contains("webSessions.revokeAll()"))
        assertTrue(module.contains("post(\"/auth/sessions/{id}/revoke\")"))
        assertTrue(module.contains("get(\"/auth/sessions\")"))
        assertTrue("login mints a named session", module.contains("webSessions.create("))
        assertTrue("JWT carries the session claim", module.contains("WEB_JWT_SESSION_CLAIM"))
        // The gate refuses a revoked session (P0.6.8 - gate extracted to WebAuthGate.kt so a
        // real Ktor test application can cover it; source-pinned here, behaviour-tested in
        // WebAuthServerTest).
        val gate = File("src/main/java/me/rerere/rikkahub/web/WebAuthGate.kt").readText().replace("\r\n", "\n")
        assertTrue(gate.contains("sessionExists = { sessionId -> webSessions.touch(sessionId) }"))
        assertTrue(gate.contains("installWebAuthGate("))
        val api = File("../web-ui/app/services/api.ts").readText().replace("\r\n", "\n")
        assertTrue("web-ui must expose a server-side revoke call", api.contains("revokeWebSession"))
        assertTrue("revoke must post to the endpoint", api.contains("post(\"auth/revoke\")"))
        val sidebar = File("../web-ui/app/components/conversation-sidebar.tsx").readText().replace("\r\n", "\n")
        assertTrue("logout must call revokeWebSession", sidebar.contains("revokeWebSession()"))
        assertFalse(
            "the old client-only clear must not be the logout path",
            sidebar.contains("clearWebAuthToken();"),
        )
    }

    @Test
    fun `unmatched api paths fall through to the json 404, not the spa`() {
        // deep-10 07-F7 - the SPA static tailcard used to swallow GET /api/typos into
        // index.html with 200; the api module registers an explicit tailcard that throws
        // the StatusPages-shaped NotFoundException, and the dead singlePageApplication
        // call (bound to the wrong receiver) is gone from the server bootstrap.
        val module = File("src/main/java/me/rerere/rikkahub/web/WebApiModule.kt").readText().replace("\r\n", "\n")
        assertTrue(module.contains("get(\"{...}\")"))
        assertTrue(module.contains("throw NotFoundException(\"Not found\")"))
        val entry = File("../web/src/main/java/me/rerere/rikkahub/webserver/Entry.kt").readText().replace("\r\n", "\n")
        assertFalse(
            "the mis-bound singlePageApplication call must stay removed",
            entry.contains("singlePageApplication()"),
        )
        assertFalse(
            "its import must stay removed",
            entry.contains("import io.ktor.server.http.content.singlePageApplication"),
        )
    }

    @Test
    fun `a burst of parallel guesses is throttled before any of them is answered`() {
        // R8.8: the check ran before the password test and the failure was recorded after it, so
        // guesses sent at the same moment all passed the check.
        val throttle = LoginThrottle()
        val now = 1_000_000L
        val allowed = (1..6).count { throttle.acquire("10.0.0.9", now) == null }
        assertEquals(3, allowed)
        throttle.recordSuccess("10.0.0.9")
        assertEquals(null, throttle.acquire("10.0.0.9", now))
    }
}
