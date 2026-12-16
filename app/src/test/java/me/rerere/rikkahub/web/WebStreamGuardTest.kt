package me.rerere.rikkahub.web

import io.ktor.client.plugins.sse.sse
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE
import io.ktor.server.sse.sse
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.sse.ServerSentEvent
import java.io.File
import java.nio.file.Files
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import io.ktor.client.plugins.sse.SSE as ClientSSE

/**
 * Revoking a browser did not cut its live streams: the gate checks a request once, and the chat
 * and events streams are single requests that run for hours. A stream now re-checks the sign-in it
 * was opened with on every heartbeat and ends (with a `signed_out` event) once it is not accepted.
 * The real routes run their bodies through the same [streamWhileSignedIn].
 */
class WebStreamGuardTest {

    private lateinit var directory: File
    private lateinit var sessions: WebSessions
    @Volatile private var password = "correct horse battery"

    @Before
    fun setUp() {
        directory = Files.createTempDirectory("web-stream-guard-test-").toFile()
        sessions = WebSessions(File(directory, WebSessions.FILE_NAME))
    }

    @After
    fun tearDown() {
        directory.deleteRecursively()
    }

    private fun ApplicationTestBuilder.app() {
        application {
            install(ContentNegotiation) { json(JsonInstant) }
            install(SSE)
            installWebAuthGate(filesDir = directory, webSessions = sessions, passwordProvider = { password })
            val guard = WebStreamGuard(directory, sessions) { password }
            routing {
                sse("/api/stream") {
                    streamWhileSignedIn(guard, HEARTBEAT) {
                        while (true) {
                            send(data = "tick")
                            delay(20)
                        }
                    }
                }
                sse("/api/once") {
                    streamWhileSignedIn(guard, HEARTBEAT) { send(data = "only") }
                }
            }
        }
    }

    private fun tokenFor(session: WebSessions.Session): String =
        buildWebJwt(effectiveWebAuthSecret(password, directory), sessionId = session.id).first

    /**
     * Opens the stream with [token], runs [signOut] once the first tick arrives, and collects until
     * the stream ends. Returns the events and how long after [signOut] it ended.
     */
    private suspend fun ApplicationTestBuilder.streamUntilEnd(
        token: String,
        signOut: () -> Unit,
    ): Pair<List<ServerSentEvent>, Long> {
        val client = createClient { install(ClientSSE) }
        val events = mutableListOf<ServerSentEvent>()
        var signedOutAt = 0L
        withTimeout(10.seconds) {
            client.sse("/api/stream", request = { header(HttpHeaders.Authorization, "Bearer $token") }) {
                incoming.collect { event ->
                    events += event
                    if (signedOutAt == 0L && event.data == "tick") {
                        signedOutAt = System.nanoTime()
                        signOut()
                    }
                }
            }
        }
        return events to (System.nanoTime() - signedOutAt) / 1_000_000
    }

    @Test
    fun `revoking a browser ends its open stream within a heartbeat`() = testApplication {
        app()
        val revoked = sessions.create("Chrome on Windows")
        val kept = sessions.create("Safari on iOS")

        val (events, endedAfterMs) = streamUntilEnd(tokenFor(revoked)) { sessions.revoke(revoked.id) }

        assertEquals(SIGNED_OUT_EVENT, events.last().event)
        assertTrue("ended ${endedAfterMs}ms after the revoke", endedAfterMs < MAX_END_MS)
        // The other browser's stream is untouched.
        val client = createClient { install(ClientSSE) }
        withTimeout(10.seconds) {
            client.sse("/api/stream", request = { header(HttpHeaders.Authorization, "Bearer ${tokenFor(kept)}") }) {
                assertEquals("tick", incoming.first().data)
            }
        }
    }

    @Test
    fun `signing out everywhere ends every open stream`() = testApplication {
        app()
        val session = sessions.create("Chrome on Windows")

        val (events, endedAfterMs) = streamUntilEnd(tokenFor(session)) {
            rotateWebAuthSalt(directory)
            sessions.revokeAll()
        }

        assertEquals(SIGNED_OUT_EVENT, events.last().event)
        assertTrue("ended ${endedAfterMs}ms after the revoke", endedAfterMs < MAX_END_MS)
    }

    @Test
    fun `changing the password ends every open stream`() = testApplication {
        app()
        val session = sessions.create("Chrome on Windows")

        val (events, endedAfterMs) = streamUntilEnd(tokenFor(session)) { password = "a new long password" }

        assertEquals(SIGNED_OUT_EVENT, events.last().event)
        assertTrue("ended ${endedAfterMs}ms after the change", endedAfterMs < MAX_END_MS)
    }

    @Test
    fun `a stream that ends on its own says nothing about signing out`() = testApplication {
        app()
        val session = sessions.create("Chrome on Windows")
        val client = createClient { install(ClientSSE) }
        val events = mutableListOf<ServerSentEvent>()

        withTimeout(10.seconds) {
            client.sse("/api/once", request = { header(HttpHeaders.Authorization, "Bearer ${tokenFor(session)}") }) {
                incoming.collect { events += it }
            }
        }

        assertEquals(listOf("only"), events.map { it.data })
        assertTrue(events.none { it.event == SIGNED_OUT_EVENT })
    }

    @Test
    fun `the guard accepts exactly what the gate accepts`() = kotlinx.coroutines.runBlocking {
        val guard = WebStreamGuard(directory, sessions) { password }
        val session = sessions.create("Chrome on Windows")
        val token = tokenFor(session)

        assertTrue(guard.accepts(token))
        assertTrue(!guard.accepts(null))
        assertTrue(!guard.accepts(token + "x"))
        sessions.revoke(session.id)
        assertTrue(!guard.accepts(token))
    }

    private companion object {
        val HEARTBEAT = 100.milliseconds
        const val MAX_END_MS = 2_000L
    }
}
