package me.rerere.rikkahub.browser

import android.content.Context
import android.webkit.WebView
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkahub.data.ai.net.EgressPolicy
import me.rerere.rikkahub.data.ai.net.hostIsBlockedLiteral
import me.rerere.rikkahub.data.ai.net.isIpLiteral
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import me.rerere.rikkahub.data.ai.net.isBlockedTarget
import me.rerere.rikkahub.browser.ReadabilityRunner.runReadability
import me.rerere.rikkahub.utils.JsonInstant

/**
 * Free-reading round - the render rung for the free reading path.
 *
 * Renders a URL in a private headless WebView and returns readable text: Readability first
 * (the same engine browser_get_text uses), body innerText as fallback. This is what makes
 * JavaScript-built pages and soft anti-bot walls readable without any paid reader service.
 *
 * The WebView runs in its own profile ([BACKGROUND_PROFILE]): none of the user's logins, no
 * third-party cookies, and it never takes the browser slot the agent's browser tools use. It
 * is closed after every read, and one read runs at a time.
 *
 * Deliberately best-effort: null (never an exception) when rendering is not possible - no
 * separate profile on this WebView, load failure, empty result, or timeout. Callers fall back
 * to their own error reporting.
 */
object RenderReader {
    const val DEFAULT_MAX_CHARS = 24_000
    const val DEFAULT_TIMEOUT_MS = 20_000L

    /** Readability results below this are treated as a miss and the body fallback runs. */
    private const val READABILITY_MIN_CHARS = 200

    private val renderLock = Mutex()

    suspend fun read(
        context: Context,
        callerConvId: String,
        url: String,
        maxChars: Int = DEFAULT_MAX_CHARS,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    ): String? = withTimeoutOrNull(timeoutMs) {
        runCatching {
            val supported = withContext(Dispatchers.Main) {
                WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)
            }
            val render = renderSessionFor(callerConvId, supported) ?: return@runCatching null
            // The render rung is a web fetch, so preflight the target with
            // the shared blocked-target predicate: a model-supplied URL must not drive the
            // headless WebView at loopback/RFC1918/CGNAT/link-local addresses. Best-effort:
            // the WebView re-resolves the name itself afterwards (TOCTOU is not closable
            // without intercepting its requests), so this refuses what can be refused up
            // front without breaking legitimate public pages.
            if (!withContext(Dispatchers.IO) { isRenderTargetAllowed(url) }) return@runCatching null
            renderLock.withLock {
                val session = HeadlessBrowserSessionPool.getOrCreate(context, render.key, render.profileName)
                try {
                    val webView = withContext(Dispatchers.Main) { session.start(render.key) }
                    withContext(Dispatchers.Main) { webView.loadUrl(url) }
                    webView.awaitReadyState(8_000L)

                    val readability = webView.runReadability(paragraphs = true)?.trim()
                    val text = readability?.takeIf { it.length >= READABILITY_MIN_CHARS }
                        ?: readBodyText(webView)
                    // A cut page used to read as a complete one: the HTTP rungs
                    // append a truncation note (READ_TRUNCATION_NOTE) while this rung silently did
                    // `take(maxChars)`. Keep the same contract so the source trail can say "partial".
                    text?.let { full ->
                        if (full.length <= maxChars) full
                        else full.take(maxChars) + RenderReader.TRUNCATION_NOTE
                    }
                } finally {
                    HeadlessBrowserSessionPool.release(render.key)
                }
            }
        }.getOrNull()
    }

    /**
     * Appended when the rendered text had to be cut. Deliberately the same
     * wording the HTTP rungs append (DeepResearchEngine.READ_TRUNCATION_NOTE) so a consumer that
     * looks for "source truncated" sees it regardless of which rung read the page.
     */
    const val TRUNCATION_NOTE = "\n\n[source truncated]"

    /** WebView profile for background reads: separate cookies and storage from the user's own. */
    const val BACKGROUND_PROFILE = "background-reading"

    /** Selector-free body text fallback, one paragraph per line of the page; null when empty. */
    private suspend fun readBodyText(webView: WebView): String? {
        val raw = withContext(Dispatchers.Main) {
            runCatching {
                webView.evaluateJavascriptAsync(
                    "(function(){try{var t=(document.body.innerText||document.body.textContent||'');" +
                        "return JSON.stringify({text:t});}catch(e){return JSON.stringify({text:''});}})()",
                )
            }.getOrNull()
        } ?: return null
        val text = runCatching {
            JsonInstant.parseToJsonElement(raw).jsonObject["text"]?.jsonPrimitive?.contentOrNull
        }.getOrNull()
        return text?.lines()
            ?.map { it.replace(Regex("\\s+"), " ").trim() }
            ?.filter { it.isNotEmpty() }
            ?.joinToString("\n\n")
            ?.takeIf { it.isNotBlank() }
    }
}

/**
 * True when [url] may be rendered: http(s) only, no blocked IP literal, and
 * no resolved address of the host in a non-routable range (the same predicate the tool
 * egress guard uses).
 *
 * A name that fails to resolve is now REFUSED (it used to be allowed
 * through, so a DNS failure skipped the check entirely). This predicate still runs before the
 * WebView resolves the name itself, so a rebinding host keeps a window between this check and
 * the connection; closing that needs the address pinned at connect time, which the WebView API
 * used here does not expose. Tracked as the deferred item 1.6b in the remediation plan.
 */
/** The headless session a background read renders in, and the WebView profile it uses. */
internal data class RenderSession(val key: String, val profileName: String)

/**
 * Background reads get their own session in [RenderReader.BACKGROUND_PROFILE], never the
 * conversation's session in the default profile (the user's logins). Null when the device's
 * WebView cannot keep a separate profile: then the page is not rendered at all.
 */
internal fun renderSessionFor(callerConvId: String, separateProfileSupported: Boolean): RenderSession? =
    if (separateProfileSupported) RenderSession("render:$callerConvId", RenderReader.BACKGROUND_PROFILE) else null

/**
 * [policy]: the private addresses this session may load (his listed servers, when browser_open set
 * them for a run he is present for; public-only otherwise). [resolve] is the phone's resolver.
 */
internal fun isRenderTargetAllowed(
    url: String,
    policy: EgressPolicy = EgressPolicy.PUBLIC_ONLY,
    resolve: (String) -> List<java.net.InetAddress> = { java.net.InetAddress.getAllByName(it).toList() },
): Boolean {
    val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return false
    val scheme = uri.scheme?.lowercase() ?: return false
    if (scheme != "http" && scheme != "https") return false
    val host = uri.host?.removePrefix("[")?.removeSuffix("]") ?: return false
    if (hostIsBlockedLiteral(host, policy)) return false
    // A literal IP was just checked whole; only a name needs resolving.
    if (isIpLiteral(host)) return true
    return runCatching {
        resolve(host).none { it.isBlockedTarget() && !policy.allowsPrivate(host, it) }
    }.getOrDefault(false)
}

/** One load in a headless browser session: may it go, and the page on top afterwards. */
internal data class HeadlessLoad(val allowed: Boolean, val topHost: String?)

/** In-page schemes that never leave the page: the blank page, inline data, the page's own blobs. */
private val IN_PAGE_SCHEMES = setOf("about", "data", "blob")

/**
 * The headless browser's check for one load ([url], top frame or not). Every load, the top page
 * or a sub-resource, is checked against [policy] bound to the page on top ([topHost]), so only a
 * page whose top host is one of his listed servers may load from, or navigate to, listed servers,
 * and a public page on top can't touch them (an image, a script or an auto-submitted form aimed at
 * his router). No top host yet: public only. A URL that doesn't parse, or isn't http(s), is refused,
 * except the in-page schemes (about:, data:, blob:). An allowed top-frame load becomes the new top.
 */
internal fun headlessLoad(
    url: String,
    isMainFrame: Boolean,
    topHost: String?,
    policy: EgressPolicy,
    resolve: (String) -> List<java.net.InetAddress> = { java.net.InetAddress.getAllByName(it).toList() },
): HeadlessLoad {
    val scheme = url.substringBefore(':', "").lowercase()
    if (scheme in IN_PAGE_SCHEMES) return HeadlessLoad(true, if (isMainFrame) null else topHost)
    val host = if (scheme == "http" || scheme == "https") url.toHttpUrlOrNull()?.host else null
    if (host == null) return HeadlessLoad(false, topHost)
    val chain = topHost?.let { policy.startingAt(it) } ?: EgressPolicy.PUBLIC_ONLY
    val allowed = isRenderTargetAllowed(url, chain, resolve)
    return HeadlessLoad(allowed, if (allowed && isMainFrame) host else topHost)
}

/**
 * The page on top after WebView started showing [pageUrl] (onPageStarted): a page can reach the top
 * without a top-frame load being checked (a server redirect, the back/forward cache), so this only
 * ever tightens. A public or unlisted page, the blank page, or a URL with no http(s) host takes the
 * top (null: public only); one of his listed servers does not: only a checked top-frame load
 * ([headlessLoad]) puts a listed host on top.
 */
internal fun topHostOnPageStarted(pageUrl: String?, topHost: String?, policy: EgressPolicy): String? {
    val host = pageUrl?.takeIf { it.startsWith("http:", true) || it.startsWith("https:", true) }?.toHttpUrlOrNull()?.host
        ?: return null
    if (host == topHost) return topHost
    return if (policy.startingAt(host).isMyServer(host)) topHost else host
}
