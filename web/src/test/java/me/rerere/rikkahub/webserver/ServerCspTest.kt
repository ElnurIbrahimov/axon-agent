package me.rerere.rikkahub.webserver

import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The web UI runs under a strict script policy: only this server's own files, plus the inline
 * start-up scripts of index.html by hash. No 'unsafe-inline' and no CDN, so a script smuggled into
 * a chat cannot run there and take the sign-in token. Pages the AI writes are shown in
 * /preview.html, the one path with a looser policy (inline scripts, esm.sh), and that policy always
 * makes the page an origin-less sandbox that may make no requests.
 */
class ServerCspTest {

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

    /** The source list of one directive, or null when the policy does not have it. */
    private fun directive(policy: String, name: String): List<String>? =
        policy.split(';')
            .map { it.trim().split(Regex("\\s+")) }
            .firstOrNull { it.first() == name }
            ?.drop(1)

    private fun policiesOn(conn: HttpURLConnection): List<String> =
        conn.headerFields.entries
            .filter { it.key.equals("Content-Security-Policy", ignoreCase = true) }
            .flatMap { it.value }

    @Test
    fun `each distinct inline script gets one hash and external scripts get none`() {
        val html = "<!DOCTYPE html><html><head><script src=\"/assets/sam.js\"></script></head><body>" +
            "<script>alert('Hello, world.');</script>" +
            "<script type=\"module\" async=\"\">window.dana = 1;</script>" +
            "<SCRIPT>alert('Hello, world.');</SCRIPT></body></html>"

        assertEquals(
            listOf(
                // The worked example of the CSP specification.
                "'sha256-qznLcsROx4GACP2dm0UCKCzCG+HiZ1guq6ZZDob/Tng='",
                "'sha256-SLmNRkKhv1XH95+TF+81iI/0oLSlUwjv5+TONqc/x/I='",
            ),
            inlineScriptHashes(html),
        )
    }

    @Test
    fun `line endings are hashed the way the browser parses them`() {
        // The HTML parser turns CRLF into LF before the browser hashes the script text.
        val windows = inlineScriptHashes("<script>import \"/assets/b.js\";\r\nconsole.log(2);</script>")
        val unix = inlineScriptHashes("<script>import \"/assets/b.js\";\nconsole.log(2);</script>")

        assertEquals(listOf("'sha256-+qeTJwgyEsUJldcgk2ID8C0ybgl1QaoT9KQ0x+QuGnk='"), unix)
        assertEquals(unix, windows)
    }

    @Test
    fun `the app policy allows its own scripts and the listed hashes, nothing inline and no cdn`() {
        val hash = "'sha256-SLmNRkKhv1XH95+TF+81iI/0oLSlUwjv5+TONqc/x/I='"
        val policy = appContentSecurityPolicy(listOf(hash))

        assertEquals(listOf("'self'", "'wasm-unsafe-eval'", hash), directive(policy, "script-src"))
        assertTrue("styles keep inline", directive(policy, "style-src")!!.contains("'unsafe-inline'"))
        assertEquals(listOf("'none'"), directive(policy, "frame-ancestors"))
        assertNull("the app itself is not sandboxed", directive(policy, "sandbox"))
    }

    @Test
    fun `the preview policy is loose only inside an origin-less sandbox that makes no requests`() {
        val policy = PREVIEW_CONTENT_SECURITY_POLICY

        assertEquals(listOf("allow-scripts"), directive(policy, "sandbox"))
        assertFalse("never same-origin", policy.contains("allow-same-origin"))
        assertEquals(listOf("'self'", "'unsafe-inline'", "https://esm.sh"), directive(policy, "script-src"))
        assertEquals(listOf("'none'"), directive(policy, "default-src"))
        assertNull("no request rights of its own", directive(policy, "connect-src"))
        assertEquals(listOf("'self'"), directive(policy, "frame-ancestors"))
        listOf("img-src", "font-src", "media-src", "frame-src", "worker-src", "style-src").forEach { name ->
            assertFalse("$name reaches nothing on this server", directive(policy, name)!!.contains("'self'"))
        }
    }

    @Test
    fun `the served web ui carries the strict policy with a hash for every inline script`() {
        val conn = open("/")
        try {
            val code = conn.responseCode
            val policies = policiesOn(conn)
            assertEquals("exactly one policy", 1, policies.size)
            val scripts = directive(policies.single(), "script-src")
            assertNotNull(scripts)
            assertEquals("'self'", scripts!!.first())
            assertFalse(scripts.contains("'unsafe-inline'"))
            assertFalse(scripts.any { it.contains("esm.sh") })
            assertNull(directive(policies.single(), "sandbox"))
            if (code == 200) {
                // The built shell is on the classpath: every inline script it serves must be allowed.
                val served = conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
                val expected = inlineScriptHashes(served)
                assertTrue("the React Router shell has inline start-up scripts", expected.isNotEmpty())
                assertEquals(listOf("'self'", "'wasm-unsafe-eval'") + expected, scripts)
            }
        } finally {
            conn.disconnect()
        }
    }

    @Test
    fun `only the preview page gets the sandboxed policy, and only that one`() {
        val conn = open(PREVIEW_PAGE_PATH)
        try {
            conn.responseCode
            assertEquals(listOf(PREVIEW_CONTENT_SECURITY_POLICY), policiesOn(conn))
            assertEquals("nosniff", conn.getHeaderField("X-Content-Type-Options"))
        } finally {
            conn.disconnect()
        }
    }

    @Test
    fun `a loose policy is never served without the sandbox`() {
        listOf("/", "/index.html", "/chat/sam", "/assets/dana.js", "/preview.html.bak", "/x/preview.html")
            .forEach { path ->
                val conn = open(path)
                try {
                    conn.responseCode
                    val policies = policiesOn(conn)
                    policies.forEach { policy ->
                        val scripts = directive(policy, "script-src").orEmpty()
                        val loose = "'unsafe-inline'" in scripts || scripts.any { it.contains("esm.sh") }
                        assertFalse("$path is loose without a sandbox", loose && directive(policy, "sandbox") == null)
                    }
                    assertFalse("$path is not the preview page", policies.contains(PREVIEW_CONTENT_SECURITY_POLICY))
                } finally {
                    conn.disconnect()
                }
            }
    }
}
