package me.rerere.rikkahub.skills

import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wire-up round - remote catalog fetcher seams: scheme policy, loopback rejection, the
 * streaming byte cap, and the non-fatal parse contract. (No MockWebServer in :app tests,
 * so the socket loop itself is exercised on device; every guard runs before any socket is
 * opened, which is what these tests pin.)
 */
class RemoteSkillCatalogFetcherTest {

    private val fetcher = RemoteSkillCatalogFetcher()

    @Test
    fun `https accepted, http rejected by default`() {
        assertNull(fetcher.urlGuard("https://example.com/catalog.json"))
        val rejected = fetcher.urlGuard("http://example.com/catalog.json")
        assertNotNull(rejected)
        assertEquals("unsupported_url_scheme", rejected!!.first)
    }

    @Test
    fun `http allowed only when https not required`() {
        val lenient = RemoteSkillCatalogFetcher(requireHttps = false)
        assertNull(lenient.urlGuard("http://example.com/catalog.json"))
    }

    @Test
    fun `loopback rejected regardless of scheme policy`() {
        val lenient = RemoteSkillCatalogFetcher(requireHttps = false)
        for (url in listOf(
            "http://127.0.0.1/catalog.json",
            "https://localhost/catalog.json",
            "https://[::1]/catalog.json",
        )) {
            val r = lenient.urlGuard(url) ?: error("expected reject for $url")
            assertEquals("loopback_host_rejected", r.first)
        }
    }

    @Test
    fun `non-http schemes rejected`() {
        assertEquals("unsupported_url_scheme", fetcher.urlGuard("ftp://example.com/c.json")!!.first)
        assertEquals("invalid_url", fetcher.urlGuard("")!!.first)
    }

    @Test
    fun `read cap accepts small bodies and rejects oversized ones`() {
        val small = """{"version": 1, "skills": []}"""
        assertEquals(small, fetcher.readCapped(small.toResponseBody("application/json".toMediaType())))

        val oversized = "x".repeat(RemoteSkillCatalogFetcher.MAX_CATALOG_BYTES + 32)
        var thrown: Throwable? = null
        try {
            fetcher.readCapped(oversized.toResponseBody("application/json".toMediaType()))
        } catch (t: Throwable) {
            thrown = t
        }
        assertNotNull("oversized body must be rejected", thrown)
        assertTrue(thrown!!.message!!.contains("body_too_large"))
    }

    @Test
    fun `fetch fails fast on guard violations without opening a socket`() = runBlocking {
        assertTrue(fetcher.fetch("http://example.com/catalog.json").isFailure)
        assertTrue(fetcher.fetch("https://127.0.0.1/catalog.json").isFailure)
        assertTrue(fetcher.fetch("https://192.168.1.5/catalog.json").isFailure)
    }

    @Test
    fun `non-routable literals beyond loopback are rejected`() {
        // Ten-lens 10-P3 - the guard used to accept RFC1918/link-local/CGNAT/ULA literals.
        assertTrue(RemoteSkillCatalogFetcher.isLoopbackHost("192.168.1.5"))
        assertTrue(RemoteSkillCatalogFetcher.isLoopbackHost("10.0.0.7"))
        assertTrue(RemoteSkillCatalogFetcher.isLoopbackHost("169.254.169.254"))
        assertTrue(RemoteSkillCatalogFetcher.isLoopbackHost("100.64.1.1"))
        assertTrue(RemoteSkillCatalogFetcher.isLoopbackHost("fc00::1"))
        assertTrue(RemoteSkillCatalogFetcher.isLoopbackHost("224.0.0.1"))

        val rejection = fetcher.urlGuard("https://192.168.1.5/catalog.json")
        assertNotNull(rejection)
        assertEquals("loopback_host_rejected", rejection!!.first)
    }
}
