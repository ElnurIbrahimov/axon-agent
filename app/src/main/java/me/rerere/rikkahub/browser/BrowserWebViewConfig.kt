package me.rerere.rikkahub.browser

import android.view.View
import android.webkit.WebSettings
import android.webkit.WebView

/**
 * Single source of truth for WebView settings shared by the foreground browser
 * ([BrowserView]) and the headless browser ([HeadlessBrowserSession]).
 *
 * Why this exists. The foreground BrowserView accumulated four white-page render
 * fixes between commits `1ac54c4b`, `3ac3b4b4`, and `a1db859c`:
 *  - `mixedContentMode` (audit P1.5.2 later moved it to NEVER_ALLOW: the compatibility
 *    upgrade rendered unknown-origin http subresources inside https pages)
 *  - `setLayerType(LAYER_TYPE_HARDWARE, null)` (Compose `AndroidView` interop loses
 *    the hardware layer inside a `Box` and the page renders all-white)
 *  - `mediaPlaybackRequiresUserGesture = false` (sites whose player JS errors out
 *    before layout settle render blank)
 *  - `userAgentString.replace("; wv)", ")")` (Hugo / Cloudflare / bot-sniff CMSes
 *    serve stripped-down content to a `wv`-marked embedded WebView)
 *
 * Those fixes lived in `BrowserView.WebViewHost` only. The headless WebView created
 * by `HeadlessBrowserSession.start` had NONE of them, so a Telegram-bot-driven
 * browse on the same site that the user just verified loads in foreground would
 * silently render an all-white PNG and stream it back to the user's chat.
 *
 * Pulling the configuration into one shared function means future fixes for either
 * mode automatically benefit the other.
 */
internal fun configureWebViewForRikka(webView: WebView) {
    webView.settings.apply {
        javaScriptEnabled = true
        domStorageEnabled = true
        // Removed in API 35 but still compile-time present and load-bearing for some
        // sites that store IndexedDB shadow data via the old WebSQL fallback.
        @Suppress("DEPRECATION")
        databaseEnabled = true
        // File access stays OFF. Skill pages are served from their own https origin
        // (SkillPageServing), so no page in this browser ever needs to read a local file.
        allowFileAccess = false
        @Suppress("DEPRECATION")
        allowFileAccessFromFileURLs = false
        allowContentAccess = false
        useWideViewPort = true
        loadWithOverviewMode = true
        setSupportMultipleWindows(false)
        javaScriptCanOpenWindowsAutomatically = false
        mediaPlaybackRequiresUserGesture = false
        builtInZoomControls = true
        displayZoomControls = false
        // Compatibility mode silently upgraded mixed-content
        // subresources (analytics/fonts/http images) inside an https page. Security-first:
        // block them instead of rendering an unknown-origin payload.
        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        userAgentString = userAgentString.replace("; wv)", ")")
    }
    // Hardware layer hint. For the foreground Activity's WebView this fixes a Compose
    // AndroidView interop quirk that produces all-white pages. For headless capture via
    // `webView.draw(canvas)` onto a software bitmap the framework falls back to the
    // software path automatically — calling this is harmless either way and keeps the
    // two code paths identical.
    webView.setLayerType(View.LAYER_TYPE_HARDWARE, null)
}
