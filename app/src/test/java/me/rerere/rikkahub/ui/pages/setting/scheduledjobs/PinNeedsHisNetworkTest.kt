package me.rerere.rikkahub.ui.pages.setting.scheduledjobs

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wave 2 (Z1-A minor): a scheduled job runs unattended, where only public addresses are reachable,
 * so a web_fetch pin aimed at one of his own servers could never run (blocked_address). The pin
 * sheet offers no Pin for it and says why.
 */
class PinNeedsHisNetworkTest {

    private val myServers = listOf("nas.lan", "100.64.0.7")

    private fun fetch(url: String) = PinCandidate("web_fetch", """{"url":"$url","method":"GET"}""")

    @Test
    fun aFetchOfHisOwnServerCannotBePinned() {
        assertTrue(pinNeedsHisNetwork(fetch("http://nas.lan:8123/api/states"), myServers))
        assertTrue(pinNeedsHisNetwork(fetch("http://100.64.0.7/status"), myServers))
        assertTrue("a private address is out of reach too", pinNeedsHisNetwork(fetch("http://192.168.1.20/"), myServers))
        assertTrue(pinNeedsHisNetwork(fetch("http://localhost:8080/"), myServers))
    }

    @Test
    fun aPublicFetchOrAnotherToolStillPins() {
        assertFalse(pinNeedsHisNetwork(fetch("https://api.example.com/v1/rates"), myServers))
        assertFalse(pinNeedsHisNetwork(PinCandidate("calendar_list_events", "{}"), myServers))
        assertFalse(pinNeedsHisNetwork(fetch("https://nas.lan.example.com/"), myServers))
    }
}
