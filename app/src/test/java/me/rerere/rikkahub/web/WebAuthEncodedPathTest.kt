package me.rerere.rikkahub.web

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import java.io.File
import java.nio.file.Files
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * deep-audit 2026-10-23 1.1 - the auth gate used to judge the RAW request target while Ktor
 * routing matches on percent-decoded segments, so an encoded or doubled-slash path reached
 * every gated handler with no token. These tests drive a real Ktor application (same harness
 * as WebAuthServerTest) rather than the pure predicate, because the defect only exists in the
 * disagreement between what the gate reads and what the router matches.
 */
class WebAuthEncodedPathTest {

    private lateinit var directory: File
    private lateinit var sessions: WebSessions

    @Before
    fun setUp() {
        directory = Files.createTempDirectory("web-auth-encoded-test-").toFile()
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
            }
        }
    }

    private fun tokenFor(sessionId: String, password: String = "hunter2"): String =
        buildWebJwt(effectiveWebAuthSecret(password, directory), sessionId = sessionId).first

    @Test
    fun `a percent-encoded api path is gated`() = testApplication {
        testApp()
        val response = client.get("/%61pi/ping")
        assertEquals(
            "an encoded segment must not reach a gated handler",
            HttpStatusCode.Unauthorized,
            response.status,
        )
    }

    @Test
    fun `a doubled-slash api path is gated`() = testApplication {
        testApp()
        val response = client.get("http://localhost//api/ping")
        assertEquals(
            "an empty path segment must not reach a gated handler",
            HttpStatusCode.Unauthorized,
            response.status,
        )
    }

    @Test
    fun `the canonical api path is still gated`() = testApplication {
        testApp()
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/ping").status)
    }

    @Test
    fun `a valid token still passes on an encoded path`() = testApplication {
        testApp()
        val session = sessions.create("Chrome on Windows")
        val response = client.get("/%61pi/ping") {
            header(HttpHeaders.Authorization, "Bearer ${tokenFor(session.id)}")
        }
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("pong", response.bodyAsText())
    }

    @Test
    fun `the predicate treats encoded and doubled paths as api traffic`() {
        assertTrue(isWebAuthGatedPath("/api/ping"))
        assertTrue(isWebAuthGatedPath("/%61pi/ping"))
        assertTrue(isWebAuthGatedPath("//api/ping"))
        assertTrue(isWebAuthGatedPath("/api//ping"))
    }
}
