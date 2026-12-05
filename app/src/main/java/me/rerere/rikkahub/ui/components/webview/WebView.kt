package me.rerere.rikkahub.ui.components.webview

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.util.Log
import android.view.ViewGroup.LayoutParams
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.unit.dp
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.net.toUri

private const val TAG = "WebView"

/** A renderer that dies again this soon after the last death is a page that kills it each time. */
private const val RENDERER_LOOP_MS = 10_000L

internal class MyWebChromeClient(private val state: WebViewState) : WebChromeClient() {
    override fun onProgressChanged(view: WebView?, newProgress: Int) {
        state.loadingProgress = newProgress / 100f
    }

    override fun onReceivedTitle(view: WebView?, title: String?) {
        super.onReceivedTitle(view, title)
        state.pageTitle = title
    }

    override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean {
        state.pushConsoleMessage(consoleMessage)
        if (consoleMessage.messageLevel() == ConsoleMessage.MessageLevel.ERROR || consoleMessage.messageLevel() == ConsoleMessage.MessageLevel.WARNING) {
            Log.e(
                TAG,
                "onConsoleMessage:  ${consoleMessage.message()}  ${consoleMessage.lineNumber()}  ${consoleMessage.sourceId()}"
            )
        }
        return super.onConsoleMessage(consoleMessage);
    }
}

/**
 * [appOnly]: the page is model-written (an ```html preview, its full-screen view, a mermaid
 * diagram). It then never leaves the app: the top page is only ever the document the app loaded
 * (a navigation he did not tap, or one to the app's own origin, is dropped), a link he taps goes
 * to his browser only after the in-app sheet shows where it goes, and every request but the
 * app's own assets gets an empty answer ([appOnlyNavigation], [appOnlyRequestAllowed]). WebViews
 * that browse the web pass false.
 */
internal class MyWebViewClient(
    private val state: WebViewState,
    private val appOnly: Boolean = false,
) : WebViewClient() {
    override fun shouldInterceptRequest(
        view: WebView,
        request: WebResourceRequest
    ): WebResourceResponse? {
        if (!appOnly) {
            return WebViewLocalAssets.intercept(view.context.applicationContext, request.url)
                ?: super.shouldInterceptRequest(view, request)
        }
        return when (appOnlyRequest(request.url.toString(), request.isForMainFrame)) {
            // An asset the app does not have still never goes to the network.
            AppOnlyRequest.SERVE_ASSET -> WebViewLocalAssets.intercept(view.context.applicationContext, request.url) ?: blockedResponse()
            AppOnlyRequest.PASS_LOCAL -> super.shouldInterceptRequest(view, request)
            AppOnlyRequest.BLOCK -> blockedResponse()
        }
    }

    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
        if (!appOnly) return super.shouldOverrideUrlLoading(view, request)
        return when (appOnlyNavigation(request.url.toString(), request.hasGesture(), request.isForMainFrame)) {
            AppOnlyNavigation.STAY -> false
            AppOnlyNavigation.DROP -> {
                Log.w(TAG, "model-written page tried to navigate itself; dropped")
                true
            }
            AppOnlyNavigation.OPEN_EXTERNALLY -> {
                // A tap can be turned into a scripted navigation: the in-app sheet shows where it
                // goes, and only Open hands it to the browser (see WebView's dialog). The first
                // one wins: a navigation the page starts seconds after his tap counts as tapped
                // too, and must not change the URL under the sheet he is reading.
                if (state.pendingExternalUrl == null) state.pendingExternalUrl = request.url.toString()
                true
            }
        }
    }

    private fun blockedResponse() =
        WebResourceResponse("text/plain", "utf-8", 204, "No Content", emptyMap(), java.io.ByteArrayInputStream(ByteArray(0)))

    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
        super.onPageStarted(view, url, favicon)
        state.isLoading = true
        state.currentUrl = url // Update current URL
    }

    override fun onPageFinished(view: WebView?, url: String?) {
        super.onPageFinished(view, url)
        state.isLoading = false
        state.loadingProgress = 0f // Reset progress when finished
        state.pageTitle = view?.title // Update title
        state.canGoBack = view?.canGoBack() == true
        state.canGoForward = view?.canGoForward() == true
    }

    // The app's WebViews share one renderer: the default (false) kills the app when it dies,
    // whichever WebView caused it. This one is dropped and composed again instead.
    override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
        Log.w(TAG, "renderer gone (crashed: ${detail.didCrash()}); the WebView is made again")
        state.onRendererGone(view)
        return true
    }
}

/** A WebView being released keeps a client that survives the renderer dying meanwhile. */
private object ReleasedWebViewClient : WebViewClient() {
    override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean = true
}

private fun WebView.resetState(
    interfaces: Map<String, Any>,
    clearClients: Boolean = false,
) {
    stopLoading()
    interfaces.forEach { (name, _) ->
        removeJavascriptInterface(name)
    }
    if (clearClients) {
        webChromeClient = null
        webViewClient = ReleasedWebViewClient
    }
}

private fun WebView.release(interfaces: Map<String, Any>) {
    resetState(interfaces, clearClients = true)
    loadUrl("about:blank")
    clearHistory()
    removeAllViews()
    destroy()
}

@SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
@Composable
fun WebView(
    state: WebViewState,
    modifier: Modifier = Modifier,
    onCreated: (WebView) -> Unit = {},
    onUpdated: (WebView) -> Unit = {},
    /** Model-written content: never navigates or loads off the app (see [MyWebViewClient]). */
    appOnly: Boolean = false,
) {
    // Remember the clients based on the state
    val webChromeClient = remember { MyWebChromeClient(state) }
    val webViewClient = remember(appOnly) { MyWebViewClient(state, appOnly) }

    Box(
        modifier = modifier
    ) {
        // A new WebView when the renderer of the old one died (MyWebViewClient.onRenderProcessGone);
        // one whose renderer died twice within 10 s is not made again, it says so instead.
        if (state.rendererStopped) {
            androidx.compose.material3.Text(
                text = androidx.compose.ui.res.stringResource(me.rerere.rikkahub.R.string.webview_preview_stopped),
                style = androidx.compose.material3.MaterialTheme.typography.bodyMedium,
                color = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(12.dp),
            )
        } else androidx.compose.runtime.key(state.rendererGeneration) {
            AndroidView(
                factory = { context ->
                    WebView(context).apply {
                        layoutParams = LayoutParams(
                            LayoutParams.MATCH_PARENT,
                            LayoutParams.MATCH_PARENT
                        )

                        state.webView = this // Assign the WebView instance to the state

                        onCreated(this)

                        settings.javaScriptEnabled = true // Enable JavaScript
                        settings.domStorageEnabled = true
                        settings.allowContentAccess = true
                        settings.apply(state.settings)

                        // Use the created clients
                        this.webChromeClient = webChromeClient
                        this.webViewClient = webViewClient
                        // A model-written page: the sink guard runs at document start in every frame
                        // (an about:blank child frame has fresh constructors the page's guard missed).
                        if (appOnly && androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.DOCUMENT_START_SCRIPT)) {
                            androidx.webkit.WebViewCompat.addDocumentStartJavaScript(this, me.rerere.rikkahub.utils.WEB_SINK_GUARD_JS, setOf("*"))
                        }

                        state.interfaces.forEach { (name, obj) ->
                            addJavascriptInterface(obj, name)
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth(), // Make WebView fill the width
                onReset = {
                    it.resetState(state.interfaces)
                    Log.d(TAG, "AndroidView: Resetting WebView")
                },
                onRelease = {
                    if (state.webView === it) {
                        state.webView = null
                    }
                    // A WebView whose renderer died can't be used again, not even to blank it.
                    if (state.isRendererGone(it)) it.destroy() else it.release(state.interfaces)
                    Log.d(TAG, "AndroidView: Releasing WebView")
                },
                update = { webView ->
                    state.webView = webView
                    state.interfaces.forEach { (name, obj) ->
                        webView.addJavascriptInterface(obj, name)
                    }
                    Log.d(TAG, "AndroidView: Updating WebView")
                    // Ensure clients are updated if state changes (though unlikely here)
                    // webView.webChromeClient = webChromeClient
                    // webView.webViewClient = webViewClient

                    // Update settings that might change
                    webView.settings.javaScriptEnabled = state.javaScriptEnabled

                    when (val content = state.content) {
                        is WebContent.Url -> {
                            val url = content.url
                            // Only load new URL if it's different from the current one or if the state forces reload
                            // Also check if the webView's url is null or blank, which might happen initially
                            val currentWebViewUrl = webView.url
                            if (url.isNotEmpty() && (currentWebViewUrl.isNullOrBlank() || url != currentWebViewUrl || state.forceReload)) {
                                webView.loadUrl(content.url, content.additionalHttpHeaders)
                                state.forceReload = false // Reset force reload flag
                            }
                        }

                        is WebContent.Data -> {
                            if (content != state.lastLoadedData || state.forceReload) {
                                webView.loadDataWithBaseURL(
                                    content.baseUrl,
                                    content.data,
                                    content.mimeType,
                                    content.encoding,
                                    content.historyUrl
                                )
                                state.lastLoadedData = content
                                state.forceReload = false
                            }
                        }

                        WebContent.NavigatorOnly -> {
                            // NO-OP: State changes related to navigation are handled by the methods in WebViewState
                        }
                    }
                    onUpdated(webView)
                }
            )
        }

        // Loading Progress Indicator
        if (state.isLoading) {
            LinearProgressIndicator(
                progress = { state.loadingProgress },
                modifier = Modifier.fillMaxWidth()
            )
        }

        // A link tapped in a model-written page: where it goes, before it leaves the app.
        state.pendingExternalUrl?.let { url ->
            val context = androidx.compose.ui.platform.LocalContext.current
            val summary = externalLinkSummary(url)
            me.rerere.rikkahub.ui.components.ui.AppConfirmDialog(
                show = true,
                title = androidx.compose.ui.res.stringResource(me.rerere.rikkahub.R.string.webview_open_external_title),
                confirmText = androidx.compose.ui.res.stringResource(me.rerere.rikkahub.R.string.webview_open_external_open),
                dismissText = androidx.compose.ui.res.stringResource(me.rerere.rikkahub.R.string.cancel),
                onConfirm = {
                    state.pendingExternalUrl = null
                    try {
                        context.startActivity(
                            android.content.Intent(android.content.Intent.ACTION_VIEW, url.toUri())
                                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    } catch (e: android.content.ActivityNotFoundException) {
                        Log.w(TAG, "no browser for a tapped link", e)
                    }
                },
                onDismiss = { state.pendingExternalUrl = null },
            ) {
                androidx.compose.foundation.layout.Column {
                    // The registrable domain leads, in bold: the part a look-alike can't fake.
                    androidx.compose.material3.Text(
                        summary.domain,
                        style = androidx.compose.material3.MaterialTheme.typography.titleMedium,
                        fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                    )
                    androidx.compose.material3.Text(
                        androidx.compose.ui.res.stringResource(me.rerere.rikkahub.R.string.webview_open_external_body, summary.host, summary.shown),
                    )
                }
            }
        }
    }
}

// --- State and Content Definition ---
sealed class WebContent {
    data class Url(
        val url: String,
        val additionalHttpHeaders: Map<String, String> = emptyMap(),
        val clearHistory: Boolean = false
    ) : WebContent()

    data class Data(
        val data: String,
        val baseUrl: String? = null,
        val encoding: String = "utf-8",
        val mimeType: String? = null,
        val historyUrl: String? = null
    ) : WebContent()

    data object NavigatorOnly : WebContent()
}

@Stable // Mark as Stable for better Compose performance
class WebViewState(
    initialContent: WebContent = WebContent.NavigatorOnly,
    val interfaces: Map<String, Any> = emptyMap(),
    val settings: WebSettings.() -> Unit = {}
) {
    // --- Content State ---
    var content: WebContent by mutableStateOf(initialContent)
    internal var forceReload: Boolean by mutableStateOf(false) // Internal state to force URL reload if needed
    internal var lastLoadedData: WebContent.Data? = null

    // --- Loading State ---
    var isLoading: Boolean by mutableStateOf(false)
        internal set // Only WebViewClients should modify this
    var loadingProgress: Float by mutableFloatStateOf(0f)
        internal set

    // --- Page Information ---
    var pageTitle: String? by mutableStateOf(null)
        internal set
    var currentUrl: String? by mutableStateOf(null)
        internal set

    // --- Navigation State ---
    var canGoBack: Boolean by mutableStateOf(false)
        internal set
    var canGoForward: Boolean by mutableStateOf(false)
        internal set

    // --- Console Message ---
    var consoleMessages: List<ConsoleMessage> by mutableStateOf(emptyList())
        internal set

    /** A link he tapped in a model-written page, waiting for Open or Cancel. */
    var pendingExternalUrl: String? by mutableStateOf(null)
        internal set

    // --- Settings ---
    var javaScriptEnabled: Boolean by mutableStateOf(true) // Example setting

    // --- WebView Instance ---
    // Hold the WebView instance internally to perform actions.
    // Be cautious with this reference, ensure it doesn't leak context.
    internal var webView: WebView? by mutableStateOf(null)

    /** Bumped when the renderer of the WebView shown dies: the composable makes a new one. */
    var rendererGeneration: Int by androidx.compose.runtime.mutableIntStateOf(0)
        internal set

    private val deadWebViews = java.util.Collections.newSetFromMap(java.util.WeakHashMap<WebView, Boolean>())

    internal fun isRendererGone(view: WebView): Boolean = view in deadWebViews

    /** The renderer died twice within [RENDERER_LOOP_MS]: the preview stops instead of reloading again. */
    var rendererStopped: Boolean by mutableStateOf(false)
        internal set

    private var lastRendererDeathMs: Long? = null

    /**
     * [view]'s renderer is gone: it can't be used again, so it is let go and a new one is composed,
     * unless the last one died less than [RENDERER_LOOP_MS] before (a page that kills it each time).
     */
    internal fun onRendererGone(view: WebView, nowMs: Long = android.os.SystemClock.elapsedRealtime()) {
        deadWebViews += view
        if (webView === view) webView = null
        val previous = lastRendererDeathMs
        lastRendererDeathMs = nowMs
        if (previous != null && nowMs - previous < RENDERER_LOOP_MS) {
            rendererStopped = true
            return
        }
        // The new WebView loads the same content again.
        lastLoadedData = null
        rendererGeneration++
    }

    // --- Public Actions ---

    fun loadUrl(
        url: String,
        additionalHttpHeaders: Map<String, String> = emptyMap()
    ) {
        // Determine if reload is needed: same URL or explicit force flag set elsewhere
        forceReload =
            (content is WebContent.Url && (content as WebContent.Url).url == url) || forceReload
        content = WebContent.Url(url, additionalHttpHeaders)
    }

    fun loadData(
        data: String,
        baseUrl: String? = null,
        encoding: String = "utf-8",
        mimeType: String? = null,
        historyUrl: String? = null
    ) {
        content = WebContent.Data(data, baseUrl, encoding, mimeType, historyUrl)
    }

    // --- Navigation Methods ---
    /** The page's selected text, up to 4,000 characters; "" when nothing is selected. */
    suspend fun selectedText(): String {
        val view = webView ?: return ""
        val raw = kotlinx.coroutines.suspendCancellableCoroutine<String?> { cont ->
            view.evaluateJavascript(
                "(function(){var s=window.getSelection();return s?s.toString().slice(0,4000):''})()",
            ) { result -> cont.resumeWith(Result.success(result)) }
        }
        if (raw.isNullOrBlank() || raw == "null") return ""
        return kotlinx.serialization.json.Json.parseToJsonElement(raw)
            .let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }
            .orEmpty()
    }

    fun goBack() {
        webView?.goBack()
    }

    fun goForward() {
        webView?.goForward()
    }

    fun reload() {
        // Set forceReload flag for URL content type to ensure `update` block reloads
        forceReload = true
        // Trigger recomposition/update by changing the content reference slightly,
        // even if the URL is the same. Assigning the same Url object might not trigger update.
        // Or simply call webView?.reload() directly.
        webView?.reload()
        // If content is Data, reloading might mean re-setting the data.
        if (content is WebContent.Data) {
            // Re-assign to trigger update block if necessary
            content = (content as WebContent.Data).copy()
        }
    }

    fun stopLoading() {
        webView?.stopLoading()
    }

    fun clearHistory() {
        webView?.clearHistory()
    }

    fun pushConsoleMessage(message: ConsoleMessage) {
        consoleMessages = consoleMessages + message
        if (consoleMessages.size > 64) { // Limit to 64 messages
            consoleMessages = consoleMessages.takeLast(64)
        }
    }
}

@Composable
fun rememberWebViewState(
    url: String = "about:blank",
    additionalHttpHeaders: Map<String, String> = emptyMap(),
    interfaces: Map<String, Any> = emptyMap(),
    settings: WebSettings.() -> Unit = {},
) = remember(url, additionalHttpHeaders) { // Use keys for better recomposition control
    WebViewState(
        initialContent = WebContent.Url(url, additionalHttpHeaders),
        interfaces = interfaces,
        settings = settings
    )
}

@Composable
fun rememberWebViewState(
    data: String,
    baseUrl: String? = null,
    encoding: String = "utf-8",
    mimeType: String? = null,
    historyUrl: String? = null,
    interfaces: Map<String, Any> = emptyMap(),
    settings: WebSettings.() -> Unit = {},
) = remember(data, baseUrl, encoding, mimeType, historyUrl) { // Use keys
    WebViewState(
        initialContent = WebContent.Data(data, baseUrl, encoding, mimeType, historyUrl),
        interfaces = interfaces,
        settings = settings
    )
}
