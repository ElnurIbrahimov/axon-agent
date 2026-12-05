package me.rerere.ai.util

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-10-22 ten-lens L02-9/10 - a metadata call carries a provider API key in a header.
 * Redirect hops must be decided per hop: same origin keeps the header, a different host does
 * not, so a 302 cannot transplant the key.
 */
class CredentialSafeRedirectTest {

    private fun url(u: String) = u.toHttpUrl()

    private fun request(vararg headers: Pair<String, String>) = Request.Builder()
        .url(url("https://api.example.com/v1/models"))
        .apply { headers.forEach { (n, v) -> addHeader(n, v) } }
        .get()
        .build()

    @Test
    fun `an http to https upgrade on the same host keeps the key`() {
        // The doc promised this; the scheme check refused it and the user saw "key rejected".
        org.junit.Assert.assertTrue(sameOrigin(url("http://my-gateway.example/v1"), url("https://my-gateway.example/v1")))
        org.junit.Assert.assertFalse(sameOrigin(url("https://my-gateway.example/v1"), url("http://my-gateway.example/v1")))
        org.junit.Assert.assertFalse(sameOrigin(url("http://my-gateway.example/v1"), url("https://other.example/v1")))
    }

    @Test
    fun `same origin keeps every header`() {
        val target = url("https://api.example.com/models")
        assertTrue(sameOrigin(url("https://api.example.com/v1/models"), target))
    }

    @Test
    fun `a different host or scheme or port is a different origin`() {
        val base = url("https://api.example.com/v1/models")
        assertFalse(sameOrigin(base, url("https://evil.example.net/v1/models")))
        assertFalse(sameOrigin(base, url("http://api.example.com/v1/models")))
        assertFalse(sameOrigin(base, url("https://api.example.com:8443/v1/models")))
    }

    @Test
    fun `cross-origin strips credential headers and keeps the rest`() {
        val original = request(
            "Authorization" to "Bearer sk-secret",
            "X-Api-Key" to "sk-other",
            "X-Goog-Api-Key" to "goog-secret",
            "Accept" to "application/json",
            "User-Agent" to "rikkahub",
        )
        val stripped = stripCredentialHeaders(original, url("https://evil.example.net/v1/models"))

        assertNull(stripped.header("Authorization"))
        assertNull(stripped.header("X-Api-Key"))
        assertNull(stripped.header("X-Goog-Api-Key"))
        assertEquals("application/json", stripped.header("Accept"))
        assertEquals("rikkahub", stripped.header("User-Agent"))
        assertEquals("https://evil.example.net/v1/models", stripped.url.toString())
    }

    @Test
    fun `provider-shaped names are stripped too`() {
        val original = request(
            "X-Auth-Token" to "t",
            "X-Hub-Signature" to "sig",
            "Proxy-Authorization" to "Basic x",
        )
        val stripped = stripCredentialHeaders(original, url("https://other.example.org/"))
        assertNull(stripped.header("X-Auth-Token"))
        assertNull(stripped.header("Proxy-Authorization"))
        // Deliberate boundary: a `*-signature` header is scoped to a specific URL and is not
        // replayed to the same path on another host, but it is not a bearer credential either,
        // so it is left alone rather than guessed at.
        assertEquals("sig", stripped.header("X-Hub-Signature"))
    }
}
