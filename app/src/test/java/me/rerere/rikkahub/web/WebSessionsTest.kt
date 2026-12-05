package me.rerere.rikkahub.web

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit 2026-10-18 P0.6.2 - named, individually revocable web sessions.
 *
 * These are the pure-JVM parts of the device-session layer: persistence, naming, last-seen
 * throttling, per-device revoke, and the JWT session claim the request gate consults.
 */
class WebSessionsTest {

    private val directory: File = Files.createTempDirectory("web-sessions-test-").toFile()
    private val file = File(directory, WebSessions.FILE_NAME)

    @After
    fun tearDown() {
        directory.deleteRecursively()
    }

    @Test
    fun `a revoke made through another instance stops the server's copy at once`() {
        // The settings screen used to build its own WebSessions; the server's cached list never
        // saw the revoke, kept letting the browser in, and wrote it back to disk on its next touch.
        var clock = 1_000L
        val server = WebSessions(file, now = { clock })
        val stolen = server.create("Stolen laptop")
        val kept = server.create("Desk PC")
        assertTrue(server.touch(stolen.id))

        WebSessions(file, now = { clock }).revoke(stolen.id)
        clock += WebSessions.TOUCH_INTERVAL_MS + 1

        assertFalse(server.touch(stolen.id))
        assertTrue(server.touch(kept.id))
        assertEquals(listOf(kept.id), WebSessions(file).list().map { it.id })
    }

    @Test
    fun `sessions are created, named, listed oldest-first and persisted`() {
        var clock = 1_000L
        val sessions = WebSessions(file, now = { clock })
        val firefox = sessions.create("Firefox on Windows")
        clock = 2_000L
        val chrome = sessions.create("Chrome on Android")

        assertEquals(listOf(firefox.id, chrome.id), sessions.list().map { it.id })
        assertEquals("Firefox on Windows", firefox.name)

        // A new instance (process restart) reloads the same document.
        val reopened = WebSessions(file, now = { clock })
        assertEquals(2, reopened.list().size)
        assertEquals("Chrome on Android", reopened.list()[1].name)
    }

    @Test
    fun `names are trimmed and capped, blank falls back to Browser`() {
        val sessions = WebSessions(file, now = { 1L })
        assertEquals("Browser", sessions.create("   ").name)
        val long = sessions.create("x".repeat(500))
        assertTrue(long.name.length <= WebSessions.MAX_NAME_CHARS)
    }

    @Test
    fun `touch marks a live session and is throttled, unknown ids fail closed`() {
        var clock = 1_000L
        val sessions = WebSessions(file, now = { clock })
        val session = sessions.create("Safari on iOS")
        val createdAt = sessions.list().first().lastSeenAt

        clock = 2_000L
        assertTrue(sessions.touch(session.id))
        assertEquals("within the throttle window the timestamp is unchanged", createdAt, sessions.list().first().lastSeenAt)

        clock = createdAt + WebSessions.TOUCH_INTERVAL_MS + 1
        assertTrue(sessions.touch(session.id))
        assertEquals(clock, sessions.list().first().lastSeenAt)
        assertFalse("a revoked/unknown session is not live", sessions.touch("not-a-session"))
    }

    @Test
    fun `revoking one device leaves the others working`() {
        val sessions = WebSessions(file, now = { 1L })
        val keep = sessions.create("Chrome on Windows")
        val revoke = sessions.create("Firefox on Linux")
        assertTrue(sessions.revoke(revoke.id))
        assertFalse("second revoke of the same id is a no-op", sessions.revoke(revoke.id))
        assertEquals(listOf(keep.id), sessions.list().map { it.id })
        assertTrue("kept session is still live", sessions.touch(keep.id))
        assertFalse("revoked session is dead", sessions.touch(revoke.id))
    }

    @Test
    fun `revoke all drops every session and the cap keeps the newest`() {
        val sessions = WebSessions(file, now = { 1L })
        repeat(WebSessions.MAX_SESSIONS + 5) { sessions.create("Browser $it") }
        assertEquals(WebSessions.MAX_SESSIONS, sessions.list().size)
        val newest = sessions.list().last().id
        assertEquals("Browser ${WebSessions.MAX_SESSIONS + 4}", sessions.list().last().name)
        sessions.revokeAll()
        assertTrue(sessions.list().isEmpty())
        assertFalse(sessions.touch(newest))
    }

    @Test
    fun `a corrupt sessions file degrades to empty instead of bricking the gate`() {
        file.writeText("{not json")
        val sessions = WebSessions(file, now = { 1L })
        assertTrue(sessions.list().isEmpty())
        // And a new login still works.
        assertNotNull(sessions.create("Chrome on Android"))
    }

    @Test
    fun `jwt carries the session id and only a valid token exposes it`() {
        val secret = "password\u0000salt"
        val (token, _) = buildWebJwt(secret, sessionId = "session-1")
        assertEquals("session-1", webJwtSessionId(secret, token))
        assertNull("a legacy token has no session id", webJwtSessionId(secret, buildWebJwt(secret).first))
        assertNull("a tampered token is invalid", webJwtSessionId(secret, token + "x"))
        assertNull(webJwtSessionId("other-secret", token))
        assertFalse(verifyWebJwt(secret, token + "x"))
    }

    @Test
    fun `gate refuses a valid signature whose session was revoked`() {
        val alive = decideWebAuth(
            password = "hunter2",
            token = "live",
            verifyToken = { true },
            sessionIdOf = { "s1" },
            sessionExists = { it == "s1" },
        )
        assertEquals(WebAuthDecision.PASS, alive)

        val revoked = decideWebAuth(
            password = "hunter2",
            token = "revoked",
            verifyToken = { true },
            sessionIdOf = { "s2" },
            sessionExists = { it == "s1" },
        )
        assertEquals(WebAuthDecision.DENY_UNAUTHORIZED, revoked)

        // Legacy token (no sid) still passes until it expires; a bad signature never does.
        assertEquals(
            WebAuthDecision.PASS,
            decideWebAuth("hunter2", "legacy", { true }, sessionIdOf = { null }),
        )
        assertEquals(
            WebAuthDecision.DENY_UNAUTHORIZED,
            decideWebAuth("hunter2", "bad", { false }, sessionIdOf = { null }),
        )
    }

    @Test
    fun `device names are derived from the user agent without being blank`() {
        assertEquals("Chrome on Windows", deviceNameFromUserAgent("Mozilla/5.0 (Windows NT 10.0) Chrome/126.0"))
        assertEquals("Safari on iOS", deviceNameFromUserAgent("Mozilla/5.0 (iPhone; CPU iPhone OS 17_0) Safari/605.1"))
        assertEquals("Firefox on Linux", deviceNameFromUserAgent("Mozilla/5.0 (X11; Linux x86_64) Firefox/128.0"))
        assertEquals("Edge on Windows", deviceNameFromUserAgent("Mozilla/5.0 (Windows NT 10.0) Edg/126.0"))
        assertEquals("Browser", deviceNameFromUserAgent(null))
        assertEquals("Browser", deviceNameFromUserAgent("   "))
        assertEquals("Chrome", deviceNameFromUserAgent("Mozilla/5.0 Chrome/126.0"))
    }
}
