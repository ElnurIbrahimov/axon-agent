package me.rerere.ai.util

import okhttp3.OkHttpClient
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.UnknownHostException

/**
 * E8: `:ai` no longer keeps its own copy of the private-address check; a URL a provider's
 * response named goes through the shared guard with the provider's own host allowed.
 */
class ProviderHostEgressTest {

    @Test
    fun `a private literal is refused unless it is the provider's own host`() {
        assertTrue(isPrivateLiteral("10.0.0.1", "api.example.com"))
        assertTrue(isPrivateLiteral("127.0.0.1", null))
        // The shared guard's ranges (E8): CGNAT is not site-local, and only :common lists it now.
        assertTrue(isPrivateLiteral("100.64.0.1", "api.example.com"))
        assertFalse(isPrivateLiteral("10.0.0.1", "10.0.0.1"))
        assertFalse(isPrivateLiteral("93.184.216.34", "api.example.com"))
        assertFalse("a name is checked when it resolves", isPrivateLiteral("example.com", null))
    }

    @Test
    fun `a name answering privately is refused unless it is the provider's own host`() {
        val other = OkHttpClient().publicOrHost("api.example.com")
        try {
            other.dns.lookup("localhost")
            fail("localhost answered loopback and was let through")
        } catch (e: UnknownHostException) {
            assertTrue(e.message.orEmpty().contains("blocked_private_address"))
        }
        assertTrue(OkHttpClient().publicOrHost("localhost").dns.lookup("localhost").isNotEmpty())
    }
}
