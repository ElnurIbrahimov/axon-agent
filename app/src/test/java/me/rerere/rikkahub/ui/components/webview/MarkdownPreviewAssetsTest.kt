package me.rerere.rikkahub.ui.components.webview

import android.app.Application
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * "Render with WebView" pulled markdown-it, KaTeX, highlight.js and mermaid from esm.sh and
 * jsdelivr, which the artifact CSP (connect/script/style limited to the app's own asset host)
 * blocks, so the preview rendered nothing. Everything it loads must be a bundled asset the
 * in-app server answers for, readable from the preview's own sub-origin.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MarkdownPreviewAssetsTest {

    private val context get() = ApplicationProvider.getApplicationContext<Application>()

    private fun asset(path: String) = context.assets.open(path).use { it.readBytes().decodeToString() }

    private fun urlsIn(text: String) = Regex("""https?://[^\s'"`)<>]+""").findAll(text).map { it.value }.toList()

    private fun assertServedCrossOrigin(url: String) {
        val response = WebViewLocalAssets.intercept(context, Uri.parse(url))
        assertNotNull("not served: $url", response)
        assertEquals("no CORS header: $url", "*", response!!.responseHeaders?.get("Access-Control-Allow-Origin"))
    }

    @Test
    fun `the preview loads nothing from the network`() {
        val remote = urlsIn(asset("html/mark.html")).filterNot { it.startsWith("$WEB_VIEW_ASSET_URL/") }
        assertEquals(emptyList<String>(), remote)
    }

    @Test
    fun `every file the preview loads is bundled and served`() {
        val local = urlsIn(asset("html/mark.html")).filter { it.startsWith("$WEB_VIEW_ASSET_URL/") }
        assertTrue(local.isNotEmpty())
        local.forEach(::assertServedCrossOrigin)
    }

    @Test
    fun `the math fonts the KaTeX stylesheet points at are bundled`() {
        val fonts = Regex("""url\((fonts/[^)]+\.woff2)\)""").findAll(asset("html/vendor/katex/katex.min.css"))
            .map { it.groupValues[1] }.toSet()
        assertTrue(fonts.size >= 10)
        fonts.forEach { assertServedCrossOrigin("$WEB_VIEW_ASSET_URL/html/vendor/katex/$it") }
    }
}
