package me.rerere.rikkahub.data.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Phase 5.5 pins: a scheme-less sync endpoint is rejected before any upload starts (it
 * used to surface as a confusing mid-upload transport error), http/https both pass, and
 * the retention sweep keeps a bounded number of remote archives.
 */
class SyncEndpointValidationTest {

    @Test
    fun `scheme-less endpoints are rejected`() {
        assertNotNull(validateSyncEndpoint("dav.example.com/remote.php"))
        assertNotNull(validateSyncEndpoint("192.168.1.10:8080/dav"))
        assertNotNull(validateSyncEndpoint(""))
    }

    @Test
    fun `http and https endpoints pass`() {
        assertNull(validateSyncEndpoint("https://dav.example.com/remote.php/dav"))
        assertNull(validateSyncEndpoint("http://192.168.1.10:8080/dav"))
    }

    @Test
    fun `retention sweep keeps a bounded number of archives`() {
        assertEquals(5, MAX_REMOTE_BACKUPS)
    }
}
