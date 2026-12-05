package me.rerere.rikkahub.browser

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import me.rerere.rikkahub.data.ai.net.EgressPolicy
import java.io.File

/**
 * Pass 3: hosts a WebView offscreen, in the application process, for headless AI-driven
 * browsing (Telegram bot / cron / sub-agent flows). The session is owned by a
 * [HeadlessBrowserSessionPool] keyed on the calling conversation id.
 *
 * **Why no system Display.** The spec considered `DisplayManager.createVirtualDisplay`
 * but that path requires a `MediaProjection` token from the user — we don't have one and
 * we don't want one. `WindowManager.addView` requires `SYSTEM_ALERT_WINDOW`, which we
 * also don't have. The chosen approach: parent the WebView to an unattached
 * [LinearLayout], drive `measure()` + `layout()` manually with a 1080x1920 size hint,
 * and let `evaluateJavascript` + `WebView.draw(canvas)` do their work without ever
 * being on screen. AndroidX WebView is happy as long as it has a valid context and a
 * laid-out parent — it doesn't check window-visibility before running JS or rendering
 * to a Canvas.
 *
 * **Visibility shim.** Some sites (notably YouTube, some maps, autoplay video) gate
 * behaviour on the Page Visibility API and refuse to run when `document.hidden === true`.
 * We override `document.visibilityState` and `document.hidden` to "visible" / `false` on
 * every `onPageStarted` so headless sessions don't fall off a cliff for the long tail of
 * sites that do this check. This is a documented spec behaviour (§Headless rendering
 * caveats) and is the load-bearing reason the headless mode is viable for v1.
 *
 * **Profile dir.** Same `${filesDir}/browser-profile/` cookies + localStorage as the
 * foreground Activity. WebView's storage paths are process-singletons, so a headless
 * session shares logged-in cookies with what the user manually browsed earlier - unless
 * [profileName] names a separate WebView profile (background reading, see RenderReader).
 *
 * **Session lifetime.** The owner ([HeadlessBrowserSessionPool]) keeps one session per
 * conv id alive across multiple tool calls. The session is torn down when:
 *  - `browser_done` fires (clears the task window; the pool sees no further activity).
 *  - The calling FGS dies (process kill: the whole pool dies with it; on next launch
 *    the AI sees `browser_session_lost` because no Mode.Headless is bound).
 *  - The pool's idle sweep evicts it (no tool call for longer than the per-task budget,
 *    `BrowserController.singleTaskTimeoutMs`, default 5 min) on the next getOrCreate — the
 *    caller hasn't run a tool in a while, the LLM has likely moved on. This is the backstop
 *    for a caller FGS that died before browser_done/release fired.
 */
class HeadlessBrowserSession(
    private val context: Context,
    private val profileName: String? = null,
) {

    private var webView: WebView? = null
    private var host: LinearLayout? = null

    /**
     * The private addresses this session's loads may reach: his listed servers when browser_open
     * opened a page for a run he is present for (his Telegram chat); public-only otherwise. Every
     * load is checked against it bound to [topHost] ([headlessLoad]). Read on WebView's network thread.
     */
    @Volatile
    var egressPolicy: EgressPolicy = EgressPolicy.PUBLIC_ONLY

    /**
     * The host of the page on top: set by browser_open, then by each top-frame load the session
     * allowed, and tightened on page start ([topHostOnPageStarted]). Null: public only.
     */
    @Volatile
    var topHost: String? = null

    /** Completed when the blank page [blankTop] loads has started (onPageStarted). */
    @Volatile
    private var blankStarted: kotlinx.coroutines.CompletableDeferred<Unit>? = null

    /**
     * Replace the page on top with about:blank and wait, at most [timeoutMs], until the blank page
     * has started: from then on the old page is gone and can't send anything. The top host is
     * cleared first (public only). True when the blank page started in time. Call off the main thread.
     */
    suspend fun blankTop(webView: WebView, timeoutMs: Long = BLANK_WAIT_MS): Boolean {
        topHost = null
        val started = kotlinx.coroutines.CompletableDeferred<Unit>().also { blankStarted = it }
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
            webView.stopLoading()
            webView.loadUrl("about:blank")
        }
        return kotlinx.coroutines.withTimeoutOrNull(timeoutMs) { started.await() } != null
    }

    /**
     * Lazily create the WebView on first call; subsequent calls return the same instance
     * so a multi-tool task reuses cookies + history. The width/height are spec-mandated
     * (1080x1920 — phone-portrait) so screenshots feed the LLM at a reasonable size and
     * sites that use `window.innerWidth` / media-queries don't fall back to mobile-mini.
     *
     * `@Synchronized` is defense in depth: callers in production go through
     * [HeadlessBrowserSessionPool.getOrCreate] which already serialises access on a
     * per-pool lock. The annotation guards the direct-call path (a future refactor or a
     * unit test) so two threads can never both pass the null-check and leak a WebView.
     */
    @Synchronized
    fun start(callerConvId: String): WebView {
        val existing = webView
        if (existing != null) return existing

        // Best-effort profile dir creation. WebView falls back to its default location if
        // creation fails — we never want to crash the headless host on first call.
        val profileDir = File(context.filesDir, "browser-profile")
        if (!profileDir.exists()) profileDir.mkdirs()

        // CookieManager is per profile; setAcceptCookie is idempotent — calling here
        // covers the case where the headless session is the FIRST WebView the process has
        // ever created (foreground BrowserActivity hasn't run, so it hasn't done this yet).
        // A separate profile that this WebView cannot provide is an error, never a quiet
        // fallback to the user's own profile.
        val separateProfile = profileName != null &&
            WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)
        check(profileName == null || separateProfile) { "this WebView has no separate profiles" }
        val cookies = if (profileName != null && WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            ProfileStore.getInstance().getOrCreateProfile(profileName).cookieManager
        } else {
            CookieManager.getInstance()
        }
        cookies.setAcceptCookie(true)

        val parent = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            // Manual measure + layout: WebView only lays itself out when its ViewParent
            // does, and an unattached LinearLayout never gets a layout pass from the OS.
            // Drive it ourselves with a fixed size so WebView.draw(canvas) can render.
            layoutParams = LinearLayout.LayoutParams(VIEWPORT_WIDTH, VIEWPORT_HEIGHT)
        }

        val wv = WebView(context).apply {
            // The profile must be set before anything else uses the WebView.
            if (profileName != null && WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                WebViewCompat.setProfile(this, profileName)
            }
            // Shared with foreground — every render-related setting (mixedContentMode,
            // hardware layer, autoplay, UA strip, file:// access) lives in
            // configureWebViewForRikka. Before this helper existed, headless mode lacked
            // the white-page render fixes from `1ac54c4b` / `3ac3b4b4` / `a1db859c` and
            // silently streamed all-white PNGs to the user's Telegram chat on the long
            // tail of mainstream sites. See BrowserWebViewConfig.kt for the history.
            configureWebViewForRikka(this)
            // Headless mode renders via WebView.draw(canvas), which CANNOT capture
            // hardware-accelerated layers — those go straight from the WebView's HW layer to
            // the GPU compositor without ever touching a software canvas. configureWebViewForRikka
            // sets LAYER_TYPE_HARDWARE for the foreground Compose-AndroidView interop case.
            // Override here: the headless WebView is offscreen, has no Compose host, and must
            // paint into a software bitmap. Without this override the streamed PNG is all
            // white. Foreground mode keeps HARDWARE because it still renders to a real screen.
            setLayerType(View.LAYER_TYPE_SOFTWARE, null)
            // Visibility shim — re-injected on every page start. WebViewClient.onPageStarted
            // fires before page JS runs, which is the only window where overriding the
            // descriptor changes future reads.
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?,
                ): Boolean {
                    // A server redirect of the top page narrows the top host now, before WebView
                    // follows it and the new page's sub-resources are judged (onPageStarted comes
                    // later, on the main thread). Narrow only: no DNS, so the main thread is fine.
                    if (request?.isRedirect == true && request.isForMainFrame) topHost = topHostOnPageStarted(request.url?.toString(), topHost, egressPolicy)
                    // Same file:// navigation gate as the foreground BrowserView: headless
                    // sessions are model-driven (Telegram/cron), so a page- or JS-initiated
                    // hop into file:// would expose app-private files to browser_get_text.
                    val toFile = request?.url?.scheme.equals("file", ignoreCase = true)
                    return toFile && view?.url?.startsWith("file:", ignoreCase = true) != true
                }

                /**
                 * Full-protocol round - SSRF redirect-hop guard for the render rung.
                 * RenderReader preflights only the INITIAL url; a public page can still
                 * 302 into loopback/RFC1918/CGNAT (or fetch it as a sub-resource and
                 * write the response into the DOM) and have that content read back.
                 * This callback runs on WebView's network thread, where DNS lookups are
                 * safe - shouldOverrideUrlLoading runs on main, where
                 * InetAddress.getAllByName can throw. Every http(s) request therefore
                 * re-checks the shared blocked-target predicate before any bytes load.
                 */
                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?,
                ): WebResourceResponse? {
                    // Checked against the page on top: a public page can't reach his listed
                    // servers, and a URL that doesn't parse (or a non-http scheme other than the
                    // in-page ones) is refused.
                    val url = request?.url?.toString().orEmpty()
                    val load = headlessLoad(url, request?.isForMainFrame == true, topHost, egressPolicy)
                    if (request?.isForMainFrame == true) topHost = load.topHost
                    if (load.allowed) return null
                    return WebResourceResponse(
                        "text/plain",
                        "utf-8",
                        403,
                        "Forbidden",
                        emptyMap(),
                        java.io.ByteArrayInputStream(ByteArray(0)),
                    )
                }

                override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    // A page that reached the top unchecked (a server redirect, back/forward) can
                    // only tighten what the session may load.
                    topHost = topHostOnPageStarted(url, topHost, egressPolicy)
                    // The tools' page (not a background render in its own profile), for YOLO's tripwire.
                    if (profileName == null) BrowserController.notePageStarted(url)
                    // browser_open's blank page has replaced the old one (blankTop).
                    if (url == "about:blank") blankStarted?.complete(Unit)
                    view.evaluateJavascript(VISIBILITY_SHIM_JS, null)
                }

                override fun onPageFinished(view: WebView, url: String?) {
                    super.onPageFinished(view, url)
                    // A blank page that finished has started too (a WebView that skips onPageStarted for it).
                    if (url == "about:blank") blankStarted?.complete(Unit)
                }

                // The app's WebViews share one renderer: the default (false) kills the app when it
                // dies, whichever WebView caused it. This session drops its dead WebView instead;
                // the next tool call sees browser_session_lost and browser_open makes a new one.
                override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                    android.util.Log.w("HeadlessBrowserSession", "renderer gone (crashed: ${detail.didCrash()}); the session's WebView is dropped")
                    dropDeadWebView(view, callerConvId)
                    return true
                }
            }
            // Per-WebView third-party cookie setting — must be called after the WebView
            // exists. setAcceptCookie above only governs first-party.
            cookies.setAcceptThirdPartyCookies(this, acceptsThirdPartyCookies(profileName))
        }

        parent.addView(
            wv,
            LinearLayout.LayoutParams(VIEWPORT_WIDTH, VIEWPORT_HEIGHT)
        )
        // Drive measure + layout manually since the parent will never be attached to a
        // window. Without this, WebView.width / WebView.height stay 0 and any draw(canvas)
        // call produces a 1x1 transparent bitmap.
        parent.measure(
            View.MeasureSpec.makeMeasureSpec(VIEWPORT_WIDTH, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(VIEWPORT_HEIGHT, View.MeasureSpec.EXACTLY),
        )
        parent.layout(0, 0, VIEWPORT_WIDTH, VIEWPORT_HEIGHT)

        host = parent
        webView = wv
        return wv
    }

    /**
     * [view]'s renderer is gone (main thread). It can't be used again: it leaves the session, is
     * destroyed, and the controller stops pointing at it; [start] makes a fresh one next time.
     */
    @Synchronized
    private fun dropDeadWebView(view: WebView, callerConvId: String) {
        if (webView === view) {
            webView = null
            host?.removeView(view)
            host = null
            if (profileName == null) BrowserController.clearModeIfHeadless(callerConvId)
        }
        view.destroy()
    }

    /**
     * Tear down the WebView and detach from its host. Idempotent. Called by the pool
     * eviction timer or on `browser_done`. Releases the JS engine and ~30 MB of resident
     * memory; not optional.
     */
    fun stop() {
        val wv = webView
        val h = host
        // Null the fields synchronously so the pool sees the session as stopped immediately,
        // even though the actual WebView teardown is marshalled to the main thread below.
        webView = null
        host = null
        if (wv == null) return
        val teardown = Runnable {
            runCatching {
                wv.stopLoading()
                wv.loadUrl("about:blank")
                h?.removeView(wv)
                wv.destroy()
            }.onFailure {
                // Teardown is best-effort — a throw here (e.g. WebView already destroyed on a
                // racing path) must not corrupt the pool's bookkeeping. Log so a genuine leak
                // is visible rather than silently swallowed.
                android.util.Log.w("HeadlessBrowserSession", "stop: WebView teardown threw", it)
            }
        }
        // WebView methods must run on the thread that created the view. start() builds the
        // WebView under Dispatchers.Main, but the pool's idle sweep calls stop() from
        // getOrCreate, which runs OFF the main thread — calling destroy() there throws the
        // "all WebView methods must be called on the same thread" violation (swallowed by the
        // runCatching), leaving the ~30 MB WebView un-destroyed and defeating the eviction.
        // Marshal the teardown onto the main looper so the memory is actually released.
        if (Looper.myLooper() == Looper.getMainLooper()) {
            teardown.run()
        } else {
            Handler(Looper.getMainLooper()).post(teardown)
        }
    }

    /** Cheap accessor for the live WebView, or null if [stop] has run. */
    fun activeWebView(): WebView? = webView

    companion object {
        // 1080x1920 is the canonical phone-portrait viewport per the spec. Most modern
        // pages adapt to this size and the screenshots stream at a reasonable resolution.
        private const val VIEWPORT_WIDTH = 1080
        private const val VIEWPORT_HEIGHT = 1920

        /** How long browser_open waits for the blank page that replaces the old one ([blankTop]). */
        const val BLANK_WAIT_MS = 5_000L

        /**
         * The visibility shim. Reads as `document.visibilityState === "visible"` no matter
         * what — the WebView is offscreen but the page can't tell. The defineProperty
         * configurable:true leaves room for future site code to re-override (which is
         * fine — the goal is the initial paint behaviour, not adversarial enforcement).
         */
        private const val VISIBILITY_SHIM_JS = """
            (function(){
                try {
                    Object.defineProperty(document, 'visibilityState', {value: 'visible', configurable: true});
                    Object.defineProperty(document, 'hidden', {value: false, configurable: true});
                } catch (e) { /* page may have already locked these — best-effort */ }
            })();
        """
    }
}

/**
 * Process-singleton pool keyed on the calling conversation id. One session per conv so a
 * multi-tool task reuses the same WebView (and its cookies) for the whole task; different
 * conversations get separate WebViews so their state can't leak across.
 *
 * Eviction: callers are expected to call [release] on `browser_done`. As a defence against
 * forgotten teardowns, [release] is idempotent and the pool size is bounded by how many
 * concurrent headless conversations the FGS host actually keeps running — Telegram bot
 * has at most one (the polling loop is single-threaded), cron jobs run sequentially in
 * their worker, and sub-agents are also serialised. So in practice the pool holds 0–1
 * sessions at a time.
 *
 * Backstop: a caller whose FGS is killed never runs [release], so its session would leak for
 * the process lifetime. Every [getOrCreate] therefore sweeps and closes sessions idle longer
 * than [idleTtlMs] first, so an abandoned WebView can't outlive one task window.
 */
object HeadlessBrowserSessionPool {

    /**
     * A pooled session plus the wall-clock millis it was last handed out by [getOrCreate].
     * The timestamp drives idle eviction: a conversation whose FGS died (so [release] never
     * fired) leaves an orphaned ~30 MB WebView behind, and without a sweep those accumulate
     * for the process lifetime. See [idleTtlMs].
     */
    private class Entry(val session: HeadlessBrowserSession, var lastUsedAtMs: Long)

    private val sessions = mutableMapOf<String, Entry>()
    private val lock = Any()

    /**
     * Idle TTL: a session untouched for longer than this is swept on the next [getOrCreate].
     * Tracks [BrowserController.singleTaskTimeoutMs] — the per-task budget the user already
     * configures in Settings → Browser. A session that hasn't run a tool for at least a full
     * task window is one the LLM has almost certainly moved on from; reusing the same value
     * keeps one knob instead of inventing a second idle constant. Read each sweep so a live
     * settings edit takes effect without restarting the pool.
     */
    private val idleTtlMs: Long get() = BrowserController.singleTaskTimeoutMs

    /**
     * Look up an existing session for [callerConvId] or construct a new one. Reusing on
     * lookup gives us cookie persistence within a multi-tool task without a separate
     * "warmup" call.
     *
     * Every call first sweeps sessions idle longer than [idleTtlMs] (excluding the one being
     * requested, whose timestamp is refreshed). This bounds the pool against the leak where a
     * caller's FGS dies before `browser_done`/[release] runs, orphaning its WebView forever.
     *
     * [profileName] applies only when the session is created; null is the user's own profile.
     */
    fun getOrCreate(context: Context, callerConvId: String, profileName: String? = null): HeadlessBrowserSession {
        synchronized(lock) {
            val now = System.currentTimeMillis()
            sweepIdleLocked(now, keep = callerConvId)
            sessions[callerConvId]?.let { it.lastUsedAtMs = now; return it.session }
            val s = HeadlessBrowserSession(context.applicationContext ?: context, profileName)
            sessions[callerConvId] = Entry(s, now)
            return s
        }
    }

    /**
     * Close + remove every session whose last use is older than [idleTtlMs], except [keep]
     * (the conv currently being served — it's about to be refreshed). Caller holds [lock].
     */
    private fun sweepIdleLocked(now: Long, keep: String?) {
        val ttl = idleTtlMs
        val stale = sessions.entries.filter { (id, entry) ->
            id != keep && (now - entry.lastUsedAtMs) > ttl
        }
        for ((id, entry) in stale) {
            // stop() is best-effort/idempotent; remove the mapping regardless so a throwing
            // teardown can't pin a dead entry in the pool forever.
            runCatching { entry.session.stop() }
            sessions.remove(id)
            // The controller's single mode slot may still be Mode.Headless for this conv,
            // pointing at the WebView stop() just destroyed. Reset it to Idle so the next tool
            // call returns browser_session_lost instead of dispatching onto a dead view.
            // clearModeIfHeadless only acts when this conv still owns the slot and never calls
            // back into the pool, so holding `lock` here is safe (no lock-order inversion).
            runCatching { BrowserController.clearModeIfHeadless(id) }
        }
    }

    /**
     * Release the session for [callerConvId]. Tears down the WebView and removes the
     * mapping; subsequent [getOrCreate] returns a fresh session. Idempotent.
     */
    fun release(callerConvId: String) {
        val e = synchronized(lock) { sessions.remove(callerConvId) } ?: return
        e.session.stop()
    }

    /** Test seam: clear all sessions. Not used in production. */
    internal fun clearAll() {
        synchronized(lock) {
            sessions.values.forEach { runCatching { it.session.stop() } }
            sessions.clear()
        }
    }

    /** Test seam: count of live sessions. Not used in production. */
    internal fun activeCount(): Int = synchronized(lock) { sessions.size }
}

/**
 * Third-party cookies stay on in the user's own profile (signed-in sites embed their login
 * frames) and off in a separate profile, which has no logins to keep.
 */
internal fun acceptsThirdPartyCookies(profileName: String?): Boolean = profileName == null
