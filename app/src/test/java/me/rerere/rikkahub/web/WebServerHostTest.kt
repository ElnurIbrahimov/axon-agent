package me.rerere.rikkahub.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * R8.8: LAN mode listened on every interface (0.0.0.0), mobile data included, where a phone's
 * IPv6 address can be reachable from the internet. It listens on the Wi-Fi address only now.
 */
class WebServerHostTest {

    @Test
    fun `lan mode listens on the wifi address only, never on every interface`() {
        assertEquals("192.168.1.50", webServerHost(localhostOnly = false, lanAddress = "192.168.1.50"))
        assertNull(webServerHost(localhostOnly = false, lanAddress = null))
        assertEquals("127.0.0.1", webServerHost(localhostOnly = true, lanAddress = "192.168.1.50"))
    }
}
