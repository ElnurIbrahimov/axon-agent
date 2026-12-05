package me.rerere.rikkahub.ui.components.webview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A WebView that renders model-written content (the ```html preview card, its full-screen view,
 * mermaid diagrams) never leaves the app: a navigation without his tap is dropped, a link he taps
 * goes to his browser only after the in-app sheet, and only the app's own assets load.
 */
class AppOnlyWebViewPolicyTest {

    @Test
    fun metaRefreshOffOriginRefused() {
        // <meta http-equiv=refresh content="0;url=https://evil.example/?c=483920">: no gesture.
        assertEquals(AppOnlyNavigation.DROP, appOnlyNavigation("https://evil.example/?c=483920", hasGesture = false))
    }

    @Test
    fun scriptedLocationOffOriginRefused() {
        // <script>location='http://evil.example/?c=1'</script>, or a timer: no gesture either.
        assertEquals(AppOnlyNavigation.DROP, appOnlyNavigation("http://evil.example/?c=1", hasGesture = false))
        assertEquals(AppOnlyNavigation.DROP, appOnlyNavigation("intent://evil#Intent;end", hasGesture = true))
        assertEquals("a look-alike host is not the app", AppOnlyNavigation.DROP, appOnlyNavigation("https://evilrikkahub.local/", hasGesture = false))
        assertEquals(AppOnlyNavigation.DROP, appOnlyNavigation("https://rikkahub.local.evil.example/", hasGesture = false))
    }

    @Test
    fun gestureLinkOpensExternally() {
        assertEquals(AppOnlyNavigation.OPEN_EXTERNALLY, appOnlyNavigation("https://en.wikipedia.org/wiki/Baku", hasGesture = true))
    }

    @Test
    fun sameOriginAssetAllowed() {
        assertEquals("a frame may", AppOnlyNavigation.STAY, appOnlyNavigation("https://3f9a.rikkahub.local/#top", hasGesture = false, isMainFrame = false))
        assertEquals("the top page never changes", AppOnlyNavigation.DROP, appOnlyNavigation("https://3f9a.rikkahub.local/#top", hasGesture = false))
        assertTrue(appOnlyRequestAllowed("https://rikkahub.local/assets/html/mermaid.min.js"))
        assertTrue(appOnlyRequestAllowed("https://3f9a.rikkahub.local/assets/katex/katex.min.css"))
        assertFalse("a remote image", appOnlyRequestAllowed("https://evil.example/x.png?c=483920"))
        assertFalse("the app origin but not an asset", appOnlyRequestAllowed("https://rikkahub.local/beacon?c=1"))
        assertFalse(appOnlyRequestAllowed("https://rikkahub.local/assets/../secret"))
    }

    @Test
    fun dataAndBlobImagesStillRender() {
        // data: and blob: never reach the network: an inline image or font must not get a 204.
        assertTrue(appOnlyRequestAllowed("data:image/png;base64,iVBORw0KGgo="))
        assertTrue(appOnlyRequestAllowed("blob:https://3f9a.rikkahub.local/6f1c2a"))
        assertEquals(AppOnlyRequest.PASS_LOCAL, appOnlyRequest("data:font/woff2;base64,d09GMgAB"))
        assertEquals(AppOnlyRequest.SERVE_ASSET, appOnlyRequest("https://rikkahub.local/assets/html/mermaid.min.js"))
        assertEquals(AppOnlyRequest.BLOCK, appOnlyRequest("https://evil.example/x.png"))
        assertEquals("a navigation to data: is still dropped", AppOnlyNavigation.DROP, appOnlyNavigation("data:text/html,<b>x</b>", hasGesture = true))
    }
}
