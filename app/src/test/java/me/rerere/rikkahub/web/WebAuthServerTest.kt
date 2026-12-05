package me.rerere.rikkahub.web

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import java.io.File
import java.nio.file.Files
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Before
import org.junit.Test

/**
 * Audit 2026-10-18 P0.6.8 - a REAL Ktor application exercises the auth gate end to end:
 * the application pipeline interceptor, routed handlers, status codes, bearer vs cookie
 * credential selection and session revocation. Before this, configureWebApi had no test
 * that booted a server; only pure decision functions were covered.
 */
class WebAuthServerTest {

    private lateinit var directory: File
    private lateinit var sessions: WebSessions

    @Before
    fun setUp() {
        directory = Files.createTempDirectory("web-auth-server-test-").toFile()
        sessions = WebSessions(File(directory, WebSessions.FILE_NAME))
    }

    @After
    fun tearDown() {
        directory.deleteRecursively()
    }

    private fun io.ktor.server.testing.ApplicationTestBuilder.testApp(password: String = "hunter2") {
        application {
            install(ContentNegotiation) { json(JsonInstant) }
            installWebAuthGate(
                filesDir = directory,
                webSessions = sessions,
                passwordProvider = { password },
            )
            routing {
                get("/api/ping") { call.respondText("pong") }
                get("/api/files/path/upload/a.png") { call.respondText("image") }
                post("/api/mutate") { call.respondText("mutated") }
                post("/api/auth/pair") { call.respondText("pair") }
                get("/api/auth/token") { call.respondText("unauthenticated-route") }
                get("/") { call.respondText("spa") }
            }
        }
    }

    private fun tokenFor(sessionId: String, password: String = "hunter2"): String =
        buildWebJwt(effectiveWebAuthSecret(password, directory), sessionId = sessionId).first

    @Test
    fun `gated api without a token is unauthorized`() = testApplication {
        testApp()
        val response = client.get("/api/ping")
        assertEquals(HttpStatusCode.Unauthorized, response.status)
    }

    @Test
    fun `a page on a foreign host is refused on every path`() = testApplication {
        // DNS rebinding: evil.example re-resolves to the phone's address, and the browser sends
        // Host: evil.example to the phone. The bootstrap routes (token, pairing) were reachable.
        testApp()
        for (path in listOf("/api/auth/token", "/", "/api/ping")) {
            val response = client.get(path) { header(HttpHeaders.Host, "evil.example") }
            assertEquals(path, 421, response.status.value)
        }
        assertEquals(421, client.post("/api/auth/pair") { header(HttpHeaders.Host, "evil.example:8080") }.status.value)
    }

    @Test
    fun `addresses and local names still reach the server`() = testApplication {
        testApp()
        for (host in listOf("192.168.1.20:8080", "localhost:8080", "axon.local", "[::1]:8080", "127.0.0.1")) {
            assertEquals(host, HttpStatusCode.OK, client.get("/api/auth/token") { header(HttpHeaders.Host, host) }.status)
        }
    }

    @Test
    fun `ungated paths still bootstrap`() = testApplication {
        testApp()
        assertEquals(HttpStatusCode.OK, client.get("/api/auth/token").status)
        assertEquals(HttpStatusCode.OK, client.get("/").status)
    }

    @Test
    fun `the pairing exchange is reachable without a token`() = testApplication {
        // Audit 2026-10-18 P0.6.3 - the browser has no token yet when it presents the
        // phone-displayed code, so /api/auth/pair must be the second ungated bootstrap path.
        testApp()
        assertEquals(HttpStatusCode.OK, client.post("/api/auth/pair").status)
    }

    @Test
    fun `a valid session token passes`() = testApplication {
        testApp()
        val session = sessions.create("Chrome on Windows")
        val response = client.get("/api/ping") {
            header(HttpHeaders.Authorization, "Bearer ${tokenFor(session.id)}")
        }
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("pong", response.bodyAsText())
    }

    @Test
    fun `a revoked session is rejected on the next request while siblings keep working`() = testApplication {
        testApp()
        val revoked = sessions.create("Firefox on Linux")
        val kept = sessions.create("Chrome on Android")
        val revokedToken = tokenFor(revoked.id)
        val keptToken = tokenFor(kept.id)

        // Both work before the revoke.
        assertEquals(
            HttpStatusCode.OK,
            client.get("/api/ping") { header(HttpHeaders.Authorization, "Bearer $revokedToken") }.status,
        )
        sessions.revoke(revoked.id)
        assertEquals(
            HttpStatusCode.Unauthorized,
            client.get("/api/ping") { header(HttpHeaders.Authorization, "Bearer $revokedToken") }.status,
        )
        assertEquals(
            HttpStatusCode.OK,
            client.get("/api/ping") { header(HttpHeaders.Authorization, "Bearer $keptToken") }.status,
        )
    }

    @Test
    fun `a tampered token is unauthorized`() = testApplication {
        testApp()
        val session = sessions.create("Chrome")
        val tampered = tokenFor(session.id) + "x"
        val response = client.get("/api/ping") {
            header(HttpHeaders.Authorization, "Bearer $tampered")
        }
        assertEquals(HttpStatusCode.Unauthorized, response.status)
    }

    @Test
    fun `a blank password fails closed with forbidden`() = testApplication {
        testApp(password = "")
        val response = client.get("/api/ping")
        assertEquals(HttpStatusCode.Forbidden, response.status)
    }

    @Test
    fun `the cookie credential is accepted for media reads but not other reads or mutations`() = testApplication {
        testApp()
        val session = sessions.create("Safari on iOS")
        val cookie = "$WEB_ACCESS_COOKIE_NAME=${tokenFor(session.id)}"

        val media = client.get("/api/files/path/upload/a.png") { header(HttpHeaders.Cookie, cookie) }
        assertEquals(HttpStatusCode.OK, media.status)
        // R8.6: chats, settings and the rest send the bearer header; the cookie no longer opens them.
        val read = client.get("/api/ping") { header(HttpHeaders.Cookie, cookie) }
        assertEquals(HttpStatusCode.Unauthorized, read.status)

        val mutation = client.post("/api/mutate") { header(HttpHeaders.Cookie, cookie) }
        assertEquals(
            "a cross-site form cannot set the Authorization header, so cookies must not authorize mutations",
            HttpStatusCode.Unauthorized,
            mutation.status,
        )

        val mutationWithBearer = client.post("/api/mutate") {
            header(HttpHeaders.Cookie, cookie)
            header(HttpHeaders.Authorization, "Bearer ${tokenFor(session.id)}")
        }
        assertEquals(HttpStatusCode.OK, mutationWithBearer.status)
    }

    @Test
    fun `legacy tokens without a session id still pass until they expire`() = testApplication {
        testApp()
        val legacy = buildWebJwt(effectiveWebAuthSecret("hunter2", directory)).first
        val response = client.get("/api/ping") {
            header(HttpHeaders.Authorization, "Bearer $legacy")
        }
        assertEquals(HttpStatusCode.OK, response.status)
    }

    @Test
    fun `a token signed with another password is unauthorized`() = testApplication {
        testApp()
        val session = sessions.create("Chrome")
        val wrong = tokenFor(session.id, password = "different-password")
        assertNotEquals("sanity: tokens differ", wrong, tokenFor(session.id))
        val response = client.get("/api/ping") {
            header(HttpHeaders.Authorization, "Bearer $wrong")
        }
        assertEquals(HttpStatusCode.Unauthorized, response.status)
    }
}
