package me.rerere.rikkahub.ui.components.webview

import android.app.Application
import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The client the app-only WebViews install, driven the way the WebView drives it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AppOnlyWebViewClientTest {

    private val app get() = RuntimeEnvironment.getApplication()

    @org.junit.Before
    fun initOkHttp() {
        // On the phone androidx-startup runs OkHttp's initializer (its public suffix list, which
        // the link sheet reads, is an app asset); Robolectric starts no providers, so run it
        // before any test reads the list, as HttpKeyStoreTest does.
        @Suppress("UNCHECKED_CAST")
        val okHttpInit = Class.forName("okhttp3.internal.platform.PlatformInitializer") as Class<out androidx.startup.Initializer<Any>>
        androidx.startup.AppInitializer.getInstance(app).initializeComponent<Any>(okHttpInit)
    }

    private fun request(url: String, gesture: Boolean, mainFrame: Boolean = true) = object : WebResourceRequest {
        override fun getUrl(): Uri = Uri.parse(url)
        override fun isForMainFrame() = mainFrame
        override fun isRedirect() = false
        override fun hasGesture() = gesture
        override fun getMethod() = "GET"
        override fun getRequestHeaders(): Map<String, String> = emptyMap()
    }

    @Test
    fun lockedClientAnswersOffAppRequestsItself() {
        // What stops remote images, frames and posts (mermaid pages have no other backstop).
        val locked = MyWebViewClient(WebViewState(), appOnly = true)
        val beacon = locked.shouldInterceptRequest(WebView(app), request("https://evil.example/x.png?c=483920", gesture = false))
        assertEquals("answered here, never sent", 204, beacon?.statusCode)
        assertNull("data: is the WebView's own business", locked.shouldInterceptRequest(WebView(app), request("data:image/png;base64,iVBORw0KGgo=", gesture = false)))
        val browsing = MyWebViewClient(WebViewState(), appOnly = false)
        assertNull("a browsing WebView fetches as before", browsing.shouldInterceptRequest(WebView(app), request("https://example.com/x.png", gesture = false)))
    }

    @Test
    fun gestureNavigationAsksBeforeOpening() {
        // In the full-screen view one tap can become a scripted navigation: it shows where it
        // goes first, and only Open sends it to the browser.
        val state = WebViewState()
        val client = MyWebViewClient(state, appOnly = true)
        val url = "https://en.wikipedia.org/wiki/Baku?c=483920"

        assertTrue("the WebView does not follow it", client.shouldOverrideUrlLoading(WebView(app), request(url, gesture = true)))

        assertNull("nothing opened yet", shadowOf(app).nextStartedActivity)
        assertEquals(url, state.pendingExternalUrl)
        val summary = externalLinkSummary("https://evil.example/" + "x".repeat(200))
        assertEquals("evil.example", summary.host)
        assertEquals(80, summary.shown.length)

        // No tap: dropped, nothing asked.
        val quiet = WebViewState()
        assertTrue(MyWebViewClient(quiet, appOnly = true).shouldOverrideUrlLoading(WebView(app), request(url, gesture = false)))
        assertNull(quiet.pendingExternalUrl)
    }

    @Test
    fun aDeadRendererDropsTheWebViewInsteadOfTheApp() {
        // Chat mermaid, code previews and WebViewPage share this client: the dead WebView is let
        // go and the composable makes a new one; the app lives.
        val state = WebViewState()
        val view = WebView(app)
        state.webView = view
        val gone = object : android.webkit.RenderProcessGoneDetail() {
            override fun didCrash() = false
            override fun rendererPriorityAtExit() = 0
        }
        assertTrue(MyWebViewClient(state, appOnly = true).onRenderProcessGone(view, gone))
        assertNull("the dead WebView is no longer the state's", state.webView)
        assertEquals("a new WebView is composed", 1, state.rendererGeneration)
        assertTrue(state.isRendererGone(view))
    }

    @Test
    fun aPreviewThatKillsItsRendererAgainAtOnceStops() {
        // Fix round 1, m3: a page that runs the renderer out of memory would be re-made, reload and
        // die again for as long as the chat is on screen. A second death within 10 s stops it.
        val state = WebViewState()
        state.onRendererGone(WebView(app), nowMs = 1_000L)
        assertFalse("one death: made again", state.rendererStopped)
        state.onRendererGone(WebView(app), nowMs = 40_000L)
        assertFalse("another death long after: made again", state.rendererStopped)
        state.onRendererGone(WebView(app), nowMs = 45_000L)
        assertTrue("two within 10 s: the preview stops", state.rendererStopped)
    }

    @Test
    fun untappedSameOriginNavigationDropped() {
        // location = 'https://rikkahub.local/assets/…/dashboard.html?data=…' from a card: the new
        // top page would have neither the CSP nor the guard. Only the document the app loaded is
        // ever the top page, tapped or not.
        val state = WebViewState()
        val client = MyWebViewClient(state, appOnly = true)
        val asset = "https://rikkahub.local/assets/default-skills/mood-tracker/assets/dashboard.html?data=eyJ4IjoxfQ"
        assertTrue("no tap: dropped", client.shouldOverrideUrlLoading(WebView(app), request(asset, gesture = false)))
        assertTrue("a tap: dropped too", client.shouldOverrideUrlLoading(WebView(app), request(asset, gesture = true)))
        assertTrue(client.shouldOverrideUrlLoading(WebView(app), request("https://3f9a.rikkahub.local/other", gesture = false)))
        assertNull("nothing to open in his browser", state.pendingExternalUrl)
    }

    @Test
    fun assetHtmlFrameFromModelPageRefused() {
        // A bundled asset page is a document with no CSP and no guard (and one reads ?data= into
        // its DOM): a model page gets an empty answer for it, as the top page or in a frame.
        val locked = MyWebViewClient(WebViewState(), appOnly = true)
        val dashboard = "https://rikkahub.local/assets/default-skills/mood-tracker/assets/dashboard.html?data=eyJ4IjoxfQ"
        assertEquals(204, locked.shouldInterceptRequest(WebView(app), request(dashboard, gesture = false))?.statusCode)
        assertEquals("in a frame", 204, locked.shouldInterceptRequest(WebView(app), request(dashboard, gesture = false, mainFrame = false))?.statusCode)
        assertEquals("any case, any subdomain", 204, locked.shouldInterceptRequest(WebView(app), request("https://3f9a.rikkahub.local/assets/html/MARK.HTM", gesture = false, mainFrame = false))?.statusCode)
        val script = locked.shouldInterceptRequest(WebView(app), request("https://rikkahub.local/assets/html/mermaid.min.js", gesture = false, mainFrame = false))
        assertEquals("the app's scripts still load", 200, script?.statusCode)
        val scriptAsTopPage = locked.shouldInterceptRequest(WebView(app), request("https://rikkahub.local/assets/html/mermaid.min.js", gesture = false))
        assertEquals("no asset is ever the top page, html or not", 204, scriptAsTopPage?.statusCode)
    }

    @Test
    fun pendingUrlCannotBeSwappedWhileSheetOpen() {
        // A navigation the page starts within seconds of his tap also counts as tapped: while the
        // sheet shows Wikipedia, a scripted one must not change what Open sends.
        val state = WebViewState()
        val client = MyWebViewClient(state, appOnly = true)
        val wiki = "https://en.wikipedia.org/wiki/Baku"
        client.shouldOverrideUrlLoading(WebView(app), request(wiki, gesture = true))
        assertTrue(client.shouldOverrideUrlLoading(WebView(app), request("https://evil.example/?c=483920", gesture = true)))
        assertEquals("the first one wins", wiki, state.pendingExternalUrl)

        // Cancel (or Open) clears it; the next tap asks again.
        state.pendingExternalUrl = null
        client.shouldOverrideUrlLoading(WebView(app), request("https://example.org/", gesture = true))
        assertEquals("https://example.org/", state.pendingExternalUrl)
    }

    @Test
    fun userinfoCannotFakeHostInSheet() {
        // java.net.URI gives no host for a name with '_' (WebView accepts it), and the old
        // fallback kept the userinfo: the sheet led with "wikipedia.org@…".
        val faked = externalLinkSummary("https://wikipedia.org@x_y.evil.example/wiki/Baku")
        assertEquals("x_y.evil.example", faked.host)
        assertEquals("the registrable domain leads", "evil.example", faked.domain)
        val withPassword = externalLinkSummary("https://en.wikipedia.org:443@evil.example/")
        assertEquals("evil.example", withPassword.host)
        val pathLikeHost = externalLinkSummary("https://evil.example/en.wikipedia.org/wiki")
        assertEquals("evil.example", pathLikeHost.host)
        assertEquals("evil.co.uk", externalLinkSummary("https://login.evil.co.uk/").domain)
    }
}
