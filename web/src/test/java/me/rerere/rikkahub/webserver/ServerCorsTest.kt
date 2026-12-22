package me.rerere.rikkahub.webserver

import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Phase-3 CORS posture: NO browser origin receives a cross-origin grant. The served SPA is
 * same-origin by construction, and the vite dev server proxies /api server-side
 * (web-ui/vite.config.ts), so the previous anyHost()/anyMethod() served no consumer and
 * only let arbitrary websites reach the API from a browser context.
 *
 * Audit 2026-10-18 P3 - this test used to preflight `/api/ping`, which does not exist: every
 * assertion ran against a 404 and proved nothing. It now exercises a real mutation endpoint
 * (`POST /api/auth/token`, deliberately unauthenticated) plus the SPA route, and checks that
 * the server is actually answering (a 404/5xx would otherwise make "no CORS header" empty).
 */
class ServerCorsTest {

    private var server: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null
    private var port = 0

    @Before
    fun start() {
        // Port 0: the system picks a free one. A port of our own choosing was taken now and then.
        val started = startWebServer(port = 0, host = "127.0.0.1") { }.start(wait = false).also { server = it }
        port = runBlocking { started.engine.resolvedConnectors().first().port }
    }

    @After
    fun stop() {
        server?.stop(200, 500)
    }

    private fun open(path: String): HttpURLConnection =
        (URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection).apply {
            connectTimeout = 5_000
            readTimeout = 5_000
        }

    private fun preflight(path: String, origin: String): HttpURLConnection {
        val conn = open(path)
        conn.requestMethod = "OPTIONS"
        conn.setRequestProperty("Origin", origin)
        conn.setRequestProperty("Access-Control-Request-Method", "POST")
        conn.setRequestProperty("Access-Control-Request-Headers", "content-type")
        conn.connect()
        return conn
    }

    private fun postWithOrigin(path: String, origin: String, body: String): HttpURLConnection {
        val conn = open(path)
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.setRequestProperty("Origin", origin)
        conn.setRequestProperty("Content-Type", "application/json")
        conn.outputStream.use { it.write(body.toByteArray()) }
        return conn
    }

    private fun noCorsGrant(conn: HttpURLConnection) {
        try {
            conn.responseCode
            assertNull("Access-Control-Allow-Origin", conn.getHeaderField("Access-Control-Allow-Origin"))
            assertNull("Access-Control-Allow-Methods", conn.getHeaderField("Access-Control-Allow-Methods"))
            assertNull("Access-Control-Allow-Credentials", conn.getHeaderField("Access-Control-Allow-Credentials"))
        } finally {
            conn.disconnect()
        }
    }

    @Test
    fun `foreign origin preflight on a real endpoint gets no grant`() {
        val conn = preflight("/api/auth/token", "http://evil.example")
        try {
            val code = conn.responseCode
            assertTrue("the endpoint must exist (not a bogus 404/5xx), got $code", code in 200..499)
            assertNull(conn.getHeaderField("Access-Control-Allow-Origin"))
            assertNull(conn.getHeaderField("Access-Control-Allow-Methods"))
        } finally {
            conn.disconnect()
        }
    }

    @Test
    fun `a cross-origin mutation gets no CORS grant`() {
        val conn = postWithOrigin("/api/auth/token", "http://evil.example", """{"password":"wrong"}""")
        try {
            val code = conn.responseCode
            assertTrue("the request must reach the endpoint, got $code", code in 400..499)
            assertNull(conn.getHeaderField("Access-Control-Allow-Origin"))
            assertNull(conn.getHeaderField("Access-Control-Allow-Credentials"))
        } finally {
            conn.disconnect()
        }
    }

    @Test
    fun `loopback dev origin gets no CORS grant either`() {
        // The vite dev server proxies /api server-side, so even the dev workflow is not
        // cross-origin; loopback browsers get the SPA itself, not an API grant.
        noCorsGrant(preflight("/api/auth/token", "http://localhost:5173"))
    }

    @Test
    fun `the same-origin SPA is actually served`() {
        // Proves the server is alive and serving the app, so the "no CORS header" assertions
        // above are about posture rather than a dead endpoint.
        val conn = open("/")
        try {
            val code = conn.responseCode
            assertTrue("SPA root should answer, got $code", code in 200..399)
            if (code == 200) {
                val contentType = conn.contentType.orEmpty()
                assertTrue("root should be HTML, was '$contentType'", contentType.contains("text/html"))
            }
            assertNull(conn.getHeaderField("Access-Control-Allow-Origin"))
        } finally {
            conn.disconnect()
        }
    }
}
