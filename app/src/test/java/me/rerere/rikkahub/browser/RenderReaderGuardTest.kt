package me.rerere.rikkahub.browser

import java.io.File
import java.net.InetAddress
import java.net.UnknownHostException
import kotlin.uuid.Uuid
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext
import me.rerere.rikkahub.data.ai.tools.local.HeadlessOpen
import me.rerere.rikkahub.data.ai.tools.local.headlessBrowserEgress
import me.rerere.rikkahub.data.ai.tools.local.openHeadlessPage
import me.rerere.rikkahub.data.ai.tools.local.openedTopHost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Ten-lens 10-P2 - the render rung preflights the target host with the shared
 * blocked-target predicate before driving the headless WebView at it.
 */
class RenderReaderGuardTest {

    @Test
    fun `loopback, private and metadata literals are refused`() {
        assertFalse(isRenderTargetAllowed("http://127.0.0.1:8080/page"))
        assertFalse(isRenderTargetAllowed("http://192.168.1.10/page"))
        assertFalse(isRenderTargetAllowed("http://10.1.2.3/page"))
        assertFalse(isRenderTargetAllowed("http://169.254.169.254/latest/meta-data"))
        assertFalse(isRenderTargetAllowed("http://100.64.0.1/page"))
    }

    @Test
    fun `non-http schemes and malformed urls are refused`() {
        assertFalse(isRenderTargetAllowed("ftp://example.com/page"))
        assertFalse(isRenderTargetAllowed("file:///etc/hosts"))
        assertFalse(isRenderTargetAllowed("not a url"))
        assertFalse(isRenderTargetAllowed(""))
    }

    @Test
    fun `an unresolvable name is refused`() {
        // audit-2026-10-23 1.6 - this used to be ALLOWED through, on the theory that the
        // WebView's load failure was the deterministic outcome. That made a DNS failure a way
        // to skip the address check entirely. Fail closed: a name we cannot resolve is a name
        // we have not checked.
        assertFalse(isRenderTargetAllowed("https://nothing.invalid/page"))
    }

    @Test
    fun `the headless session refuses disallowed targets on every load hop`() {
        // Full-protocol round - the preflight only sees the initial url; a redirect (or a
        // sub-resource fetch the page turns into DOM text) could still reach
        // loopback/RFC1918. The session's WebViewClient must re-check each request.
        val src = File("src/main/java/me/rerere/rikkahub/browser/HeadlessBrowserSession.kt").readText().replace("\r\n", "\n")
        assertTrue(src.contains("shouldInterceptRequest"))
        // Every load against the session's My servers policy, bound to the page on top.
        assertTrue(src.contains("headlessLoad(url, request?.isForMainFrame == true, topHost, egressPolicy)"))
        assertTrue(src.contains("topHost = topHostOnPageStarted(url, topHost, egressPolicy)"))
        assertTrue(src.contains("var egressPolicy: EgressPolicy = EgressPolicy.PUBLIC_ONLY"))
        // browser_open sets the run's policy, and puts the opened page on top only after the old
        // page is gone (fix round 2, N1): openHeadlessPage clears the top first, binds, blanks the
        // old page and waits for the blank to start, then sets the top and loads.
        // (Built from two parts: the pin classifier counts that folder name followed by a slash as a build input.)
        val tools = File(File("src/main/java/me/rerere/rikkahub/data/ai", "tools"), "local/BrowserTools.kt").readText().replace("\r\n", "\n")
        assertTrue(tools.contains("session.egressPolicy = headlessBrowserEgress(invocationContext, myServers)"))
        val open = tools.indexOf("val opened = openHeadlessPage(")
        assertTrue(open > 0)
        assertTrue(tools.indexOf("setTop = { session.topHost = it }", open) > open)
        assertTrue(tools.indexOf("openedHost = openedTopHost(url)", open) > open)
        assertTrue(tools.indexOf("blank = { session.blankTop(webView) }", open) > open)
        assertTrue("start runs inside bind, after the top is cleared", tools.indexOf("session.start(callerConvId)", open) > open)
        assertFalse("no early widening", tools.contains("session.topHost = openedTopHost(url)"))
        // The session's blank wait completes on the blank page's own start.
        assertTrue(src.contains("if (url == \"about:blank\") blankStarted?.complete(Unit)"))
    }

    /**
     * Fix round 2, N1: browser_open never hands the listed allowance to the page still on top: the
     * top is cleared first, and set to the opened host only after the old page was replaced by a
     * blank one that actually started.
     */
    @Test
    fun browserOpenNeverGrantsAllowanceToPreviousPage() {
        val steps = mutableListOf<String>()
        var top: String? = "example.com" // the old public page on top
        fun step(name: String) { steps += "$name(top=$top)" }
        val opened = kotlinx.coroutines.runBlocking {
            openHeadlessPage(
                setTop = { top = it; steps += "setTop($it)" },
                openedHost = "192.168.1.1",
                bind = { step("bind"); true },
                blank = { step("blank"); true },
                load = { step("load"); "loaded" },
            )
        }
        assertEquals(HeadlessOpen.Loaded("loaded"), opened)
        assertEquals(
            listOf("setTop(null)", "bind(top=null)", "blank(top=null)", "setTop(192.168.1.1)", "load(top=192.168.1.1)"),
            steps,
        )
        // A blank page that never started: the call fails and nothing is on top.
        top = "example.com"
        steps.clear()
        val timedOut = kotlinx.coroutines.runBlocking {
            openHeadlessPage(setTop = { top = it }, openedHost = "192.168.1.1", bind = { true }, blank = { false }, load = { steps += "load" })
        }
        assertEquals(HeadlessOpen.BlankTimedOut, timedOut)
        assertEquals(null, top)
        assertTrue(steps.isEmpty())
    }

    /**
     * Fix round 3, N10: blankTop itself, which the test above fakes. It clears the top first, arms
     * the wait before it loads the blank page (a start that comes quickly is not missed), waits at
     * most its timeout and answers false when the blank page never started; the top stays cleared.
     */
    @Test
    fun blankTopWaitIsBoundedAndLeavesTheTopCleared() {
        val src = File("src/main/java/me/rerere/rikkahub/browser/HeadlessBrowserSession.kt").readText().replace("\r\n", "\n")
        val body = src.substringAfter("suspend fun blankTop(webView: WebView, timeoutMs: Long = BLANK_WAIT_MS): Boolean {", "")
            .substringBefore("\n    }\n")
        val clear = body.indexOf("topHost = null")
        val arm = body.indexOf(".also { blankStarted = it }")
        val stop = body.indexOf("webView.stopLoading()")
        val load = body.indexOf("webView.loadUrl(\"about:blank\")")
        assertTrue("the top is cleared first", clear >= 0 && clear < arm)
        assertTrue("the wait is armed before the old page is stopped and the blank one loads", arm in 0 until stop && stop < load)
        assertTrue(
            "bounded, and false when the blank page never started",
            body.trimEnd().endsWith("return kotlinx.coroutines.withTimeoutOrNull(timeoutMs) { started.await() } != null"),
        )
        assertFalse("nothing in it puts a host back on top", body.substringAfter("topHost = null").contains("topHost ="))
        assertTrue(src.contains("const val BLANK_WAIT_MS = 5_000L"))
    }

    @Test
    fun busyBindLeavesNoAllowance() {
        var top: String? = "example.com"
        var blanked = false
        val opened = kotlinx.coroutines.runBlocking {
            openHeadlessPage(
                setTop = { top = it },
                openedHost = "nas.lan",
                bind = { false },
                blank = { blanked = true; true },
                load = { "loaded" },
            )
        }
        assertEquals(HeadlessOpen.Busy, opened)
        assertEquals("the old page keeps nothing", null, top)
        assertFalse(blanked)
    }

    private val mine = listOf("nas.lan", "192.168.1.20")
    private val resolve: (String) -> List<InetAddress> = { host ->
        mapOf("nas.lan" to "192.168.1.30", "router.lan" to "192.168.1.1", "example.com" to "93.184.216.34")[host]
            ?.let { listOf(InetAddress.getByName(it)) } ?: throw UnknownHostException(host)
    }

    /** A run he is present for, with his list (the policy browser_open gives his Telegram chat). */
    private val present = me.rerere.rikkahub.data.ai.net.EgressPolicy.myServers(
        me.rerere.rikkahub.data.ai.net.MyServers.entries(mine), interactive = true,
    )

    private fun load(url: String, top: String?, mainFrame: Boolean = false) = headlessLoad(url, mainFrame, top, present, resolve)

    /** M4: the browser in his Telegram chat may open his listed servers (and only them). */
    @Test
    fun headlessBrowserListedHostAllowedInOwnerChannel() {
        val telegram = Uuid.random()
        HeadlessConversations.markOwnerChannel(telegram)
        me.rerere.rikkahub.data.ai.memory.OwnerDirectChats.mark(telegram)
        val cron = Uuid.random()
        HeadlessConversations.mark(cron)
        try {
            val owner = ToolInvocationContext(callerConversationId = telegram.toString(), isHeadless = true, isOwnerChannel = true)
            val policy = headlessBrowserEgress(owner, mine)
            val top = openedTopHost("http://nas.lan:8080/")
            assertTrue(headlessLoad("http://nas.lan:8080/", true, top, policy, resolve).allowed)
            assertTrue("another listed server", headlessLoad("http://192.168.1.20/api", false, top, policy, resolve).allowed)
            assertTrue("public sub-resources still load", headlessLoad("https://example.com/app.js", false, top, policy, resolve).allowed)
            assertFalse("an unlisted LAN host", headlessLoad("http://router.lan/", false, top, policy, resolve).allowed)
            assertFalse("never loopback", headlessLoad("http://127.0.0.1:8080/", false, top, policy, resolve).allowed)

            // A scheduled job's browser ignores the list.
            val job = ToolInvocationContext(callerConversationId = cron.toString(), isHeadless = true)
            assertFalse(headlessLoad("http://nas.lan:8080/", true, top, headlessBrowserEgress(job, mine), resolve).allowed)
            // And with no policy the session stays public-only.
            assertFalse(isRenderTargetAllowed("http://nas.lan:8080/", resolve = resolve))
        } finally {
            HeadlessConversations.unmark(telegram)
            HeadlessConversations.unmark(cron)
        }
    }

    // ---- Fix round 1, I2: every load is checked against the page on top --------------------

    @Test
    fun publicTopPageCannotLoadListedServer() {
        // A public page he opened, or one that reached the top, can't touch his servers: not as an
        // image or script, not as a form post or navigation (router CSRF).
        assertFalse(load("http://192.168.1.20/goform/setReboot", top = "example.com").allowed)
        assertFalse(load("http://nas.lan/apply.cgi", top = "example.com", mainFrame = true).allowed)
        assertTrue(load("https://example.com/app.js", top = "example.com").allowed)
        assertFalse("no top yet: public only", load("http://nas.lan/", top = null).allowed)
    }

    @Test
    fun listedTopPageLoadsListedServer() {
        assertTrue(load("http://nas.lan/api/status", top = "nas.lan").allowed)
        assertTrue(load("http://192.168.1.20/x.js", top = "nas.lan").allowed)
        val next = load("http://192.168.1.20/", top = "nas.lan", mainFrame = true)
        assertTrue(next.allowed)
        assertEquals("a main-frame load moves the top", "192.168.1.20", next.topHost)
        assertFalse("still never an unlisted LAN host", load("http://router.lan/", top = "nas.lan").allowed)
    }

    @Test
    fun unparseableUrlFailsClosed() {
        for (url in listOf("http://[::1", "ht tp://nas.lan/", "file:///data/data/x/databases/app.db", "intent://x#Intent;end", "content://x/y", "")) {
            assertFalse(url, load(url, top = "nas.lan").allowed)
        }
        // The blank page and in-page data stay usable; a blank top drops any allowance.
        assertTrue(load("about:blank", top = "nas.lan").allowed)
        assertTrue(load("data:text/html,hi", top = "nas.lan").allowed)
        assertEquals(null, load("about:blank", top = "nas.lan", mainFrame = true).topHost)
        // browser_open of something with no http(s) host starts public-only.
        assertEquals(null, openedTopHost("about:blank"))
        assertEquals(null, openedTopHost("nas.lan/admin"))
        assertFalse(load("http://nas.lan/", top = openedTopHost("about:blank")).allowed)
    }

    @Test
    fun navigationFromListedToPublicDropsAllowance() {
        val toPublic = load("https://example.com/firmware-notes", top = "nas.lan", mainFrame = true)
        assertTrue(toPublic.allowed)
        assertEquals("example.com", toPublic.topHost)
        assertFalse(load("http://nas.lan/goform/setReboot", top = toPublic.topHost).allowed)
        // A page that reached the top without a checked main-frame load (a server redirect, the
        // back/forward cache) can only tighten: a public page takes the top, a listed one does not.
        assertEquals("example.com", topHostOnPageStarted("https://example.com/", "nas.lan", present))
        assertEquals("example.com", topHostOnPageStarted("http://nas.lan/", "example.com", present))
        assertEquals(null, topHostOnPageStarted("about:blank", "nas.lan", present))
        assertEquals("nas.lan", topHostOnPageStarted("http://nas.lan/other", "nas.lan", present))
    }

    /**
     * Fix round 2, N3: a server redirect of the top page (his NAS's open redirect to a public page)
     * narrows the top host as WebView follows it, before the new page's sub-resources are judged,
     * not only once onPageStarted is posted to the main thread later.
     */
    @Test
    fun serverRedirectUpdatesTopHostBeforeSubresources() {
        val src = File("src/main/java/me/rerere/rikkahub/browser/HeadlessBrowserSession.kt").readText().replace("\r\n", "\n")
        val override = src.substringAfter("override fun shouldOverrideUrlLoading(").substringBefore("override fun shouldInterceptRequest(")
        assertTrue(
            "the redirect hop narrows the top in shouldOverrideUrlLoading",
            override.contains("if (request?.isRedirect == true && request.isForMainFrame) topHost = topHostOnPageStarted(request.url?.toString(), topHost, egressPolicy)"),
        )
        // What that update does: a redirect to a public page takes the top, so the evil page's first
        // image aimed at his router is judged against it; a redirect to a listed host never widens.
        val afterRedirect = topHostOnPageStarted("https://evil.example/landing", "nas.lan", present)
        assertEquals("evil.example", afterRedirect)
        assertFalse(load("http://192.168.1.20/goform/setReboot", top = afterRedirect).allowed)
        assertEquals("example.com", topHostOnPageStarted("http://nas.lan/", "example.com", present))
    }

    @Test
    fun `the reader preflights before binding the webview`() {
        val src = File("src/main/java/me/rerere/rikkahub/browser/RenderReader.kt").readText().replace("\r\n", "\n")
        assertTrue(src.contains("isRenderTargetAllowed(url)"))
        assertTrue(src.contains("return@runCatching null"))
    }
}
