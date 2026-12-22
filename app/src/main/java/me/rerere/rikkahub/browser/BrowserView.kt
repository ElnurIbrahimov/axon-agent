package me.rerere.rikkahub.browser

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.util.Log
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.unit.dp
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.BuildConfig
import java.io.File
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * Top-level Compose root for [BrowserActivity]. Lays out:
 *   - [BrowserAddressBar] (top — read-only URL + nav controls)
 *   - [WebView] embedded via AndroidView (middle — fills weight=1f)
 *   - [BrowserAiStripe] (bottom — AI status, expandable to recent actions list)
 *
 * The WebView is created exactly once via `remember { WebView(ctx).apply { … } }` and
 * reused across recompositions — recreating it on every recomp would lose page state
 * and re-fetch the URL. Same pattern as Phase 19's WebViewPage.
 */
@OptIn(ExperimentalUuidApi::class)
@Composable
fun BrowserView(
    onWebViewReady: (WebView) -> Unit,
    onUrlChange: (String) -> Unit,
    onTitleChange: (String) -> Unit,
    onLoadProgress: (Int) -> Unit,
    onCanGoBackChange: (Boolean) -> Unit,
    onCanGoForwardChange: (Boolean) -> Unit,
    canGoBackState: MutableState<Boolean>,
    canGoForwardState: MutableState<Boolean>,
    currentUrlState: MutableState<String>,
    currentTitleState: MutableState<String>,
    loadProgressState: MutableState<Int>,
    onClose: () -> Unit,
    onBackTap: () -> Unit,
    onForwardTap: () -> Unit,
    onRefreshTap: () -> Unit,
    onStopAi: () -> Unit,
    onNavigate: (String) -> Unit,
    initialUrl: String,
    conversationId: Uuid?,
) {
    val waiting = rememberWaitingOverPage(conversationId)
    val stop = stopWithWaiting(waiting, onStopAi)
    Scaffold(
        topBar = {
            BrowserAddressBar(
                url = currentUrlState.value,
                canGoBack = canGoBackState.value,
                canGoForward = canGoForwardState.value,
                onClose = onClose,
                onBack = onBackTap,
                onForward = onForwardTap,
                onRefresh = onRefreshTap,
                onStopAi = stop,
                onNavigate = onNavigate,
            )
        },
        bottomBar = {
            BrowserAiStripe(onStopAi = stop)
        },
        containerColor = MaterialTheme.colorScheme.surface,
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                if (loadProgressState.value in 1..99) {
                    LinearProgressIndicator(
                        progress = { loadProgressState.value / 100f },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                WebViewHost(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    initialUrl = initialUrl,
                    onWebViewReady = onWebViewReady,
                    onUrlChange = onUrlChange,
                    onTitleChange = onTitleChange,
                    onLoadProgress = onLoadProgress,
                    onCanGoBackChange = onCanGoBackChange,
                    onCanGoForwardChange = onCanGoForwardChange,
                )
            }
            // Bottom-anchored mini-chat overlay. Self-hides when conversationId is null
            // (manual launch from Settings without a chat context).
            BrowserMiniChat(
                conversationId = conversationId,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(bottom = 8.dp),
            )
            // Last, so nothing covers it: leaving this screen to answer in the chat closes the page.
            BrowserWaitingCard(
                waiting = waiting,
                modifier = Modifier
                    .consumeWindowInsets(innerPadding)
                    .imePadding(),
            )
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun WebViewHost(
    modifier: Modifier = Modifier,
    initialUrl: String,
    onWebViewReady: (WebView) -> Unit,
    onUrlChange: (String) -> Unit,
    onTitleChange: (String) -> Unit,
    onLoadProgress: (Int) -> Unit,
    onCanGoBackChange: (Boolean) -> Unit,
    onCanGoForwardChange: (Boolean) -> Unit,
) {
    val ctx = LocalContext.current
    val navigationScope = rememberCoroutineScope()
    // Bumped when the renderer dies: the dead WebView is let go and a new one opens the last page.
    var generation by remember { androidx.compose.runtime.mutableIntStateOf(0) }
    val lastUrl = remember { arrayOfNulls<String>(1) }
    val lastGoneAt = remember { longArrayOf(0L) }
    // Construct the WebView ONCE — `remember` survives recomp + (with key=Unit) survives
    // configuration changes (the Activity declares `configChanges` so the system never
    // recreates us). Recreating per-recomp would reset history, scroll, and JS state.
    val webView = remember(generation) {
        // Enable Chrome DevTools attachment ONLY in debug builds. In release, leaving
        // this on lets anyone with adb (lent phone, ADB-over-WiFi attacker) attach
        // chrome://inspect and read the WebView's cookies / localStorage / authenticated
        // session bodies. Gate behind BuildConfig.DEBUG — turning Chrome inspection on
        // in release is a privacy posture choice the user never consented to.
        if (BuildConfig.DEBUG) WebView.setWebContentsDebuggingEnabled(true)
        WebView(ctx).apply {
            // WebView derives its CSS viewport height (100vh/100dvh/percentage heights)
            // from its LayoutParams, not from its actual measured/laid-out size. Without
            // this, the default WRAP_CONTENT makes vh/% heights resolve to 0 even though
            // Compose's AndroidView correctly sizes the view on screen (measured on
            // device: innerHeight=774 but 100vh=0). HeadlessBrowserSession already sets
            // its own fixed-size LayoutParams for the same reason; MATCH_PARENT here lets
            // the real Compose-driven size flow through instead.
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )

            // Shared with HeadlessBrowserSession — every render-related setting
            // (mixedContentMode, hardware layer, autoplay, UA strip, file:// access)
            // lives in configureWebViewForRikka so foreground + headless behave
            // identically. See BrowserWebViewConfig.kt for the why.
            configureWebViewForRikka(this)

            // Profile dir is informational — the global WebView databases live where the
            // WebView wants. We create the dir ourselves in BrowserActivity.onCreate so
            // Pass 3's "Clear browsing data" has a stable target to wipe.
            File(ctx.filesDir, "browser-profile").apply { if (!exists()) mkdirs() }

            webViewClient = object : WebViewClient() {
                // Skill pages come from each skill's own https origin (SkillPageServing); the
                // browser never loads file:// documents, so file access stays off throughout.
                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?,
                ): WebResourceResponse? =
                    serveSkillPage(ctx, request?.url) ?: super.shouldInterceptRequest(view, request)

                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?,
                ): Boolean {
                    // Block page/JS-initiated navigation into file://: a browsed page (or eval'd
                    // JS) must not steer the WebView into app-private files and read them back
                    // via browser_get_text. Skill pages no longer need file:// at all.
                    if (request?.url?.scheme.equals("file", ignoreCase = true)) return true
                    // A public page (or prompt-injected script on it) must not steer the
                    // browser into loopback/LAN/link-local hosts and have browser_get_text read
                    // the response back (pageNavigationVerdict).
                    val target = request?.url
                    val currentUrl = view?.url
                    val currentHost = currentUrl?.let { current ->
                        runCatching { current.toUri().host }.onFailure { me.rerere.rikkahub.data.ai.tools.logReadbackFailure(it) }.getOrNull()
                    }
                    return when (pageNavigationVerdict(target?.scheme, target?.host, currentHost)) {
                        PageNavigation.ALLOW -> false
                        PageNavigation.BLOCK -> true
                        // A sub-frame cannot be read back by the browser tools; leave it alone.
                        PageNavigation.CHECK -> if (request?.isForMainFrame != true) {
                            false
                        } else {
                            val url = target.toString()
                            navigationScope.launch {
                                val allowed = withContext(Dispatchers.IO) { isRenderTargetAllowed(url) }
                                if (allowed) {
                                    runCatching {
                                        view?.loadUrl(url, currentUrl?.let { mapOf("Referer" to it) }.orEmpty())
                                    }
                                }
                            }
                            true
                        }
                    }
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    // The page the tools act on, for YOLO's tripwire (a click on his router page).
                    BrowserController.notePageStarted(url)
                    if (url != null) {
                        lastUrl[0] = url
                        onUrlChange(url)
                    }
                }

                // The app's WebViews share one renderer: the default (false) kills the app when it
                // dies, whichever WebView caused it. The dead one is unbound and destroyed; a new
                // WebView opens the last page and is bound in its place.
                override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                    Log.w("AxonWebView", "renderer gone (crashed: ${detail.didCrash()}); the browser WebView is made again")
                    BrowserController.unbind(view)
                    (view.parent as? ViewGroup)?.removeView(view)
                    view.destroy()
                    // A page that kills the renderer again at once is not reopened in a loop.
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (lastGoneAt[0] != 0L && now - lastGoneAt[0] < 10_000L) lastUrl[0] = "about:blank"
                    lastGoneAt[0] = now
                    generation++
                    return true
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    if (url != null) onUrlChange(url)
                    onCanGoBackChange(view?.canGoBack() == true)
                    onCanGoForwardChange(view?.canGoForward() == true)
                    // Adb-friendly white-page diagnostic, debug builds only. Filter:
                    //   adb logcat -s AxonWebView
                    // Dumps body innerText length + first 100 chars + meta viewport so
                    // you can tell at a glance whether the DOM is populated (render bug)
                    // or empty (load bug) without needing chrome://inspect. Release builds
                    // neither run the script nor write page text to the system log.
                    if (BuildConfig.DEBUG) {
                        view?.evaluateJavascript(
                            """
                            JSON.stringify({
                              rs: document.readyState,
                              docLen: (document.documentElement ? document.documentElement.outerHTML.length : 0),
                              bodyLen: (document.body ? document.body.innerText.length : 0),
                              children: (document.body ? document.body.children.length : 0),
                              firstText: (document.body ? document.body.innerText.slice(0, 100) : ''),
                              viewport: (function(){var m=document.querySelector('meta[name=viewport]');return m?m.content:'';})()
                            })
                            """.trimIndent(),
                        ) { json ->
                            Log.d("AxonWebView", "onPageFinished $url -> $json")
                        }
                    }
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?,
                ) {
                    super.onReceivedError(view, request, error)
                    val isMainFrame = request?.isForMainFrame == true
                    // The address and the error text name the site being browsed: debug builds only.
                    val detail = if (BuildConfig.DEBUG) " url=${request?.url} desc=${error?.description}" else ""
                    Log.w(
                        "AxonWebView",
                        "onReceivedError mainFrame=$isMainFrame code=${error?.errorCode}$detail",
                    )
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    onLoadProgress(newProgress)
                }
                override fun onReceivedTitle(view: WebView?, title: String?) {
                    if (title != null) onTitleChange(title)
                }
                override fun onConsoleMessage(message: ConsoleMessage?): Boolean {
                    // Surface page-side console.log / console.error to logcat so a debug build
                    // can be checked for white pages from a terminal without DevTools. Release
                    // drops the line: it carries the page's script address and whatever the page
                    // prints. Returning true either way stops Chromium printing it itself.
                    if (message != null && BuildConfig.DEBUG) {
                        val priority = when (message.messageLevel()) {
                            ConsoleMessage.MessageLevel.ERROR -> Log.ERROR
                            ConsoleMessage.MessageLevel.WARNING -> Log.WARN
                            ConsoleMessage.MessageLevel.DEBUG -> Log.DEBUG
                            else -> Log.INFO
                        }
                        Log.println(
                            priority,
                            "AxonWebViewConsole",
                            "${message.sourceId()}:${message.lineNumber()} ${message.message()}",
                        )
                    }
                    return true
                }
            }

            // An older message may still carry a file:// skill page; open it on the skill's
            // origin instead (file access is never granted).
            val start = lastUrl[0] ?: initialUrl
            loadUrl(skillPageUrlFromFileUrl(start, skillsRootOf(ctx)) ?: start)
            onWebViewReady(this)
        }
    }

    androidx.compose.runtime.key(generation) {
        AndroidView(
            modifier = modifier,
            factory = { webView },
        )
    }
}
