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
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.io.File
import java.nio.file.Files
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * W5 - "Sign out" in a browser called the global revoke, which signed every browser out. The
 * browser's own sign-out now ends only its session (`POST /api/auth/logout`), behind the real gate.
 */
class WebLogoutRouteTest {

    private lateinit var directory: File
    private lateinit var sessions: WebSessions

    @Before
    fun setUp() {
        directory = Files.createTempDirectory("web-logout-test-").toFile()
        sessions = WebSessions(File(directory, WebSessions.FILE_NAME))
    }

    @After
    fun tearDown() {
        directory.deleteRecursively()
    }

    private fun ApplicationTestBuilder.testApp() {
        application {
            install(ContentNegotiation) { json(JsonInstant) }
            installWebAuthGate(filesDir = directory, webSessions = sessions, passwordProvider = { PASSWORD })
            routing {
                route("/api") {
                    webLogoutRoute(sessions, directory, webSessionCookieFlags(secure = false)) { PASSWORD }
                    get("/ping") { call.respondText("pong") }
                }
            }
        }
    }

    private fun tokenFor(session: WebSessions.Session): String =
        buildWebJwt(effectiveWebAuthSecret(PASSWORD, directory), sessionId = session.id).first

    @Test
    fun `sign out ends only the caller's session and expires its cookie`() = testApplication {
        testApp()
        val mine = sessions.create("Chrome on Windows")
        val other = sessions.create("Safari on iOS")

        val response = client.post("/api/auth/logout") {
            header(HttpHeaders.Authorization, "Bearer ${tokenFor(mine)}")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(true, JsonInstant.parseToJsonElement(response.bodyAsText()).jsonObject["sessionEnded"]?.jsonPrimitive?.boolean)
        val cookie = response.headers[HttpHeaders.SetCookie].orEmpty()
        assertTrue(cookie, cookie.startsWith("$WEB_ACCESS_COOKIE_NAME=;") && "Max-Age=0" in cookie)
        assertEquals(listOf(other.id), sessions.list().map { it.id })
        val mineAgain = client.get("/api/ping") { header(HttpHeaders.Authorization, "Bearer ${tokenFor(mine)}") }
        assertEquals(HttpStatusCode.Unauthorized, mineAgain.status)
        val otherStill = client.get("/api/ping") { header(HttpHeaders.Authorization, "Bearer ${tokenFor(other)}") }
        assertEquals(HttpStatusCode.OK, otherStill.status)
    }

    @Test
    fun `a sign-in from before sessions is not reported as ended`() = testApplication {
        testApp()
        val other = sessions.create("Safari on iOS")
        // Minted before tokens named a session: the gate still takes it until it expires.
        val legacy = buildWebJwt(effectiveWebAuthSecret(PASSWORD, directory), sessionId = null).first

        val response = client.post("/api/auth/logout") { header(HttpHeaders.Authorization, "Bearer $legacy") }

        assertEquals(HttpStatusCode.OK, response.status)
        val answer = JsonInstant.parseToJsonElement(response.bodyAsText()).jsonObject
        assertEquals("the phone says it could not end it", false, answer["sessionEnded"]?.jsonPrimitive?.boolean)
        assertTrue("the cookie still expires", "Max-Age=0" in response.headers[HttpHeaders.SetCookie].orEmpty())
        assertEquals("no other browser is signed out", listOf(other.id), sessions.list().map { it.id })
    }

    @Test
    fun `sign out without a token is stopped at the gate`() = testApplication {
        testApp()
        sessions.create("Chrome on Windows")

        assertEquals(HttpStatusCode.Unauthorized, client.post("/api/auth/logout").status)
        assertEquals(1, sessions.list().size)
    }

    @Test
    fun `the sessions list marks the caller's own session`() {
        val first = sessions.create("Chrome on Windows")
        val second = sessions.create("Safari on iOS")

        val listed = sessions.list().toWebSessionDtos(callerSessionId = second.id)

        assertEquals(listOf(first.id to false, second.id to true), listed.map { it.id to it.current })
        assertTrue(sessions.list().toWebSessionDtos(callerSessionId = null).none { it.current })
    }

    @Test
    fun `only a valid bearer token names the caller's session`() = testApplication {
        val session = sessions.create("Chrome on Windows")
        var seen: List<String?> = emptyList()
        application {
            routing {
                get("/who") {
                    seen = seen + callerWebSessionId(call, PASSWORD, directory)
                    call.respondText("ok")
                }
            }
        }
        client.get("/who") { header(HttpHeaders.Authorization, "Bearer ${tokenFor(session)}") }
        client.get("/who") { header(HttpHeaders.Cookie, "$WEB_ACCESS_COOKIE_NAME=${tokenFor(session)}") }
        client.get("/who") { header(HttpHeaders.Authorization, "Bearer ${tokenFor(session)}x") }

        assertEquals(session.id, seen[0])
        assertNull("the cookie is a media credential only", seen[1])
        assertNull("a token that does not verify names nobody", seen[2])
    }

    private companion object {
        const val PASSWORD = "correct horse battery"
    }
}
