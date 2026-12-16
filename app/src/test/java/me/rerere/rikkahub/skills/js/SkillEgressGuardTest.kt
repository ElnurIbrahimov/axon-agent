package me.rerere.rikkahub.skills.js

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * deep-10 04-F5 - pins the allowed_hosts guard: the URL interceptor cannot see WebSocket
 * handshakes (Android WebView does not route them through shouldInterceptRequest), so an
 * allowlist in force must also carry a CSP (connect-src pinned) and a prelude that removes
 * the non-interceptable constructors. The runner wiring itself is source-pinned here.
 */
class SkillEgressGuardTest {

    @Test
    fun `webrtc and dns prefetch are closed too`() {
        val out = injectAllowedHostsGuard("<html><head></head><body></body></html>", setOf("api.example.com"))
        org.junit.Assert.assertTrue(out.contains("RTCPeerConnection"))
        org.junit.Assert.assertTrue(out.contains("x-dns-prefetch-control"))
    }

    @Test
    fun `csp is null without an allowlist`() {
        assertNull(allowedHostsCsp(null))
        assertNull(allowedHostsCsp(emptySet()))
    }

    @Test
    fun `csp pins connect-src to every declared host scheme`() {
        val csp = allowedHostsCsp(setOf("api.example.com", "cdn.example.com"))!!
        assertTrue(
            csp.contains(
                "connect-src http://api.example.com https://api.example.com wss://api.example.com " +
                    "http://cdn.example.com https://cdn.example.com wss://cdn.example.com"
            )
        )
        assertTrue(
            csp.contains(
                "form-action http://api.example.com https://api.example.com " +
                    "http://cdn.example.com https://cdn.example.com"
            )
        )
        assertTrue(csp.contains("object-src 'none'"))
        assertTrue(csp.contains("default-src 'none'"))
    }

    @Test
    fun `prelude injected right after the head element`() {
        val html = "<html><head><script>var x=1;</script></head><body></body></html>"
        val out = injectAllowedHostsGuard(html, setOf("api.example.com"))
        val headEnd = out.indexOf("<head>") + "<head>".length
        assertEquals("<script>(function(){", out.substring(headEnd, headEnd + "<script>(function(){".length))
        assertTrue(out.contains("'WebSocket','WebSocketStream','WebTransport','EventSource'].forEach(function(n){"))
        assertTrue(out.contains("Object.defineProperty(window,n,{value:undefined,writable:false,configurable:false})"))
        assertTrue(out.contains("Object.defineProperty(Navigator.prototype,'sendBeacon'"))
        assertTrue("original html preserved", out.endsWith("</head><body></body></html>"))
    }

    @Test
    fun `prelude handles head with attributes and a missing head`() {
        val withAttrs = injectAllowedHostsGuard("<HTML><HEAD lang=\"en\"><script>s</script>", setOf("h"))
        assertTrue(withAttrs.contains("<HEAD lang=\"en\"><script>(function(){"))
        val noHead = injectAllowedHostsGuard("<html><body>x</body></html>", setOf("h"))
        assertTrue(noHead.startsWith("<script>(function(){"))
    }

    @Test
    fun `guard is a passthrough without an allowlist`() {
        val html = "<html><head></head></html>"
        assertEquals(html, injectAllowedHostsGuard(html, null))
        assertEquals(html, injectAllowedHostsGuard(html, emptySet()))
    }

    @Test
    fun `runner wires csp, prelude and interceptor together`() {
        val runner = java.io.File("src/main/java/me/rerere/rikkahub/skills/js/JsSkillRunner.kt").readText().replace("\r\n", "\n")
        assertTrue(runner.contains("headers[\"Content-Security-Policy\"] = it"))
        assertTrue(runner.contains("injectAllowedHostsGuard(html, allowedHosts)"))
    }

    /**
     * T8: a skill page that navigates away leaves its entry document's CSP and prelude behind.
     * Only https navigation goes, and with an allowlist only to the skill's origin or a listed
     * host; the data and the secret are handed over once, to the entry document.
     */
    @Test
    fun `T8, a skill page navigates only over https to its origin or a listed host, and is triggered once`() {
        val origin = "skill-abc.appassets.androidplatform.net"
        val listed = setOf("api.example.com")
        assertTrue(skillNavigationAllowed("https", origin, origin, listed))
        assertTrue(skillNavigationAllowed("https", "API.example.com", origin, listed))
        assertFalse(skillNavigationAllowed("https", "other.example.com", origin, listed))
        assertFalse("a data: page carries no CSP", skillNavigationAllowed("data", null, origin, listed))
        assertFalse(skillNavigationAllowed("http", "api.example.com", origin, listed))
        assertFalse("off https even without a list", skillNavigationAllowed("data", null, origin, null))
        assertTrue("without a list any https page, as before", skillNavigationAllowed("https", "other.example.com", origin, null))

        val entry = "https://$origin/skill/index.html"
        assertTrue(skillTriggerDue(entry, entry, alreadyTriggered = false))
        assertFalse("once", skillTriggerDue(entry, entry, alreadyTriggered = true))
        assertFalse("never a page it navigated to", skillTriggerDue("data:text/html,x", entry, alreadyTriggered = false))
        assertFalse(skillTriggerDue("https://api.example.com/", entry, alreadyTriggered = false))
    }
}
