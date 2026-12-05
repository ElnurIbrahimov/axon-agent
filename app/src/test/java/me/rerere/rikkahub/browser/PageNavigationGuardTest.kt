package me.rerere.rikkahub.browser

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * A page (or a script injected into it) steering the user's browser to another host. The guard
 * used to refuse only private IP literals, so `http://localhost:8080/` (the web companion, Termux
 * services) or `http://router.lan/` loaded, and browser_get_text could read the answer back.
 */
class PageNavigationGuardTest {

    private fun verdict(target: String, current: String? = "news.example.com", scheme: String = "https") =
        pageNavigationVerdict(scheme, target, current)

    @Test
    fun `private literals stay blocked`() {
        listOf("127.0.0.1", "192.168.1.1", "10.0.0.5", "169.254.169.254", "[::1]")
            .forEach { assertEquals(it, PageNavigation.BLOCK, verdict(it)) }
    }

    @Test
    fun `local-only names are blocked without a lookup`() {
        listOf(
            "localhost", "LOCALHOST.", "app.localhost", "router", "nas.local", "printer.lan",
            "hub.home.arpa", "svc.internal", "2130706433",
        ).forEach { assertEquals(it, PageNavigation.BLOCK, verdict(it)) }
    }

    @Test
    fun `other names are resolved before the page may go there`() {
        // A public-looking name can still point at 192.168.x.x.
        assertEquals(PageNavigation.CHECK, verdict("rebind.example.net"))
    }

    @Test
    fun `public literals, same-host moves and non-web schemes pass`() {
        assertEquals(PageNavigation.ALLOW, verdict("93.184.216.34"))
        // A local page the user opened deliberately keeps working inside itself.
        assertEquals(PageNavigation.ALLOW, verdict("localhost", current = "localhost", scheme = "http"))
        assertEquals(PageNavigation.ALLOW, verdict("example.com", scheme = "intent"))
        assertEquals(PageNavigation.ALLOW, pageNavigationVerdict("https", null, "news.example.com"))
    }
}
