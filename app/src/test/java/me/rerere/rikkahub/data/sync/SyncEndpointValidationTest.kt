package me.rerere.rikkahub.data.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 5.5 pins: a scheme-less sync endpoint is rejected before any upload starts (it
 * used to surface as a confusing mid-upload transport error), and the retention sweep keeps a
 * bounded number of remote archives.
 *
 * Plain http used to pass with a log line only, so the server login could cross the internet
 * unprotected. It is refused for a server on the internet, with what to change; a server on his own
 * network keeps working with no setting to find.
 */
class SyncEndpointValidationTest {

    @Test
    fun `scheme-less endpoints are rejected`() {
        assertNotNull(validateSyncEndpoint("dav.example.com/remote.php"))
        assertNotNull(validateSyncEndpoint("192.168.1.10:8080/dav"))
        assertNotNull(validateSyncEndpoint(""))
    }

    @Test
    fun `https endpoints pass`() {
        assertNull(validateSyncEndpoint("https://dav.example.com/remote.php/dav"))
        assertNull(validateSyncEndpoint("https://192.168.1.10:8080/dav"))
    }

    @Test
    fun `plain http to a server on the internet is refused, saying what to change`() {
        for (url in listOf("http://dav.example.com/remote.php/dav", "http://203.0.113.7/dav", "http://nas.example.org/dav")) {
            val refusal = validateSyncEndpoint(url)
            assertNotNull(url, refusal)
            assertTrue(url, refusal!!.startsWith("Plain http:// is refused for a server on the internet"))
            assertTrue(url, "https://" in refusal)
        }
    }

    @Test
    fun `plain http to his own network keeps working with no switch`() {
        for (url in listOf(
            "http://10.0.0.2/dav",
            "http://172.16.4.1:5005/",
            "http://192.168.1.10/remote.php/dav",
            "http://169.254.10.20/dav",
            "http://127.0.0.1:8080/dav",
            "http://localhost/dav",
            "http://[fe80::1]/dav",
            "http://[fd12:3456::5]:8080/",
            "http://nas.local/dav",
            "http://nas/dav",
        )) {
            assertNull(url, validateSyncEndpoint(url))
        }
    }

    @Test
    fun `a saved public http server is flagged in its settings`() {
        assertTrue(isPublicHttpSyncEndpoint("http://dav.example.com/remote.php/dav"))
        assertFalse(isPublicHttpSyncEndpoint("http://192.168.1.10/dav"))
        assertFalse(isPublicHttpSyncEndpoint("https://dav.example.com/dav"))
    }

    @Test
    fun `retention sweep keeps a bounded number of archives`() {
        assertEquals(5, MAX_REMOTE_BACKUPS)
    }
}
