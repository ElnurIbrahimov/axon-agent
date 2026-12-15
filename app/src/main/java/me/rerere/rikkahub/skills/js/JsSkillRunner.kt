package me.rerere.rikkahub.skills.js

import android.content.Context
import android.os.Looper
import android.util.Log
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewAssetLoader
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.common.android.Logging
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.util.UUID

private const val TAG = "JsSkillRunner"

/**
 * Phase 18 — runs a skill's JavaScript inside a hidden WebView and returns the result to
 * the LLM. Mirrors Google AI Edge Gallery's contract exactly so any skill written for
 * Gallery's format (with `window['ai_edge_gallery_get_result'](data, secret)`) works
 * verbatim in this app.
 *
 * Lifecycle: create one WebView per invocation, load the entry document from the skill's
 * per-skill virtual https origin (see [skillOriginHost]),
 * wait for `onPageFinished`, evaluate the trigger script, await the result via the
 * `AiEdgeGallery.onResultReady(json)` JS-bridge callback, then destroy the WebView.
 *
 * Per-call timeout: 60s wall-clock — matches Gallery's safety net at AgentChatScreen:246.
 *
 * Thread model: WebView is touchable only on the main thread. The runner launches all
 * WebView ops on `Dispatchers.Main` and suspends the calling coroutine on a
 * CompletableDeferred until the JS bridge fires.
 *
 * Result JSON shape (matches Gallery):
 * ```
 * {
 *   "result": "string text the LLM should see",
 *   "image": { "base64": "..." },                      // optional
 *   "webview": { "iframe": true, "url": "...", "aspectRatio": 1.333 }, // optional
 *   "error": "string, if anything failed"              // optional
 * }
 * ```
 */
class JsSkillRunner(private val context: Context) {

    sealed class Result {
        data class Ok(val parsed: ParsedResult) : Result()
        data class Err(val code: String, val detail: String) : Result()
    }

    /**
     * Decoded shape of the JS skill's return value. Any combination of [text], [imageBase64],
     * and [webviewUrl] may be present — Gallery's contract permits a skill to return both an
     * image AND a text summary. The runner exposes whatever the JS produced; the caller
     * decides how to fold it into the chat surface.
     */
    data class ParsedResult(
        val text: String? = null,
        val imageBase64: String? = null,
        val webviewUrl: String? = null,
        val webviewIframe: Boolean = true,
        val webviewAspectRatio: Float = 4f / 3f,
        val error: String? = null,
    )

    /**
     * Run [scriptFile] with [data] (and optional [secret] for skills that need an API key).
     * Returns either a [Result.Ok] with parsed return values or [Result.Err] with a stable
     * code the caller can surface to the LLM.
     *
     * Caller must ensure [scriptFile] is inside the skill's directory — JsSkillRunner does
     * NOT path-validate. The `run_js` tool factory does that via SkillManager.
     */
    suspend fun runScript(
        scriptFile: File,
        skillRootDir: File? = null,
        data: String,
        secret: String = "",
        /** From the skill's `allowed_hosts:` frontmatter - null disables host filtering. */
        allowedHosts: Set<String>? = null,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    ): Result {
        if (!scriptFile.exists() || !scriptFile.isFile) {
            return Result.Err("script_not_found", "no JS skill script at ${scriptFile.absolutePath}")
        }
        return withContext(Dispatchers.Main) {
            val deferred = CompletableDeferred<String>()
            var webView: WebView? = null
            try {
                // Root the asset loader at the SKILL ROOT (not the script's immediate parent) so a
                // script in a subdirectory (e.g. scripts/index.html) can still fetch sibling
                // resources elsewhere in the skill (../assets/x, ../lib/y) — matching the skill
                // format. Falls back to the script's parent when the caller didn't supply a root.
                val rootDir = (skillRootDir ?: scriptFile.parentFile)
                    ?: return@withContext Result.Err("script_not_found", "skill script has no parent directory")
                // Path of the script relative to the skill root → the rest of the served URL, so
                // the WebView loads the same file regardless of how deep the script sits. Guard
                // against a script that doesn't resolve under the root (falls back to its name).
                val relPath = runCatching { scriptFile.relativeTo(rootDir).invariantSeparatorsPath }
                    .getOrNull()?.takeIf { it.isNotBlank() && !it.startsWith("..") }
                    ?: scriptFile.name
                // Serve the skill directory over a virtual https origin via WebViewAssetLoader
                // instead of loading it from file://. The asset loader confines reads to THIS
                // skill's subtree, so a malicious skill can no longer fetch arbitrary app-private
                // files (databases/, datastore) the way a file:// page with universal access could.
                //
                // InternalStoragePathHandler derives the response MIME from the file name, so an
                // entry document whose name isn't *.html (e.g. "index.htm" or extensionless) is
                // served as application/octet-stream and the WebView never parses it as HTML;
                // ai_edge_gallery_get_result is then never defined and the run dies with
                // script_timeout. Wrap the handler so ONLY the top-level entry relPath has its
                // response rewritten to text/html; every other resource/subresource keeps the
                // MIME the handler inferred (so scripts, images, CSS still load correctly).
                val storageHandler = WebViewAssetLoader.InternalStoragePathHandler(context, rootDir)
                val htmlEntryHandler = WebViewAssetLoader.PathHandler { path ->
                    val response = storageHandler.handle(path) ?: return@PathHandler null
                    val entry = if (path == relPath && response.mimeType != "text/html") {
                        WebResourceResponse(
                            "text/html",
                            response.encoding,
                            response.statusCode,
                            response.reasonPhrase,
                            response.responseHeaders,
                            response.data,
                        )
                    } else {
                        response
                    }
                    // When the skill declares allowed_hosts the entry
                    // document carries the CSP (connect-src pinned to those hosts - covers
                    // WebSocket/EventSource, which Android WebView never routes through
                    // shouldInterceptRequest) plus a prelude that removes those
                    // constructors before any skill script can grab a secret-bearing handle.
                    if (path != relPath || allowedHosts == null) return@PathHandler entry
                    val headers = (entry.responseHeaders ?: emptyMap()).toMutableMap()
                    allowedHostsCsp(allowedHosts)?.let { headers["Content-Security-Policy"] = it }
                    val entryFile = File(rootDir, path)
                    if (entryFile.length() in 0..MAX_GUARD_INJECT_BYTES) {
                        val html = entry.data.use { it.readBytes().toString(Charsets.UTF_8) }
                        val injected = injectAllowedHostsGuard(html, allowedHosts)
                        WebResourceResponse(
                            "text/html",
                            "utf-8",
                            entry.statusCode,
                            entry.reasonPhrase,
                            headers,
                            ByteArrayInputStream(injected.toByteArray(Charsets.UTF_8)),
                        )
                    } else {
                        WebResourceResponse(
                            "text/html",
                            "utf-8",
                            entry.statusCode,
                            entry.reasonPhrase,
                            headers,
                            entry.data,
                        )
                    }
                }
                // Each skill is served from its OWN subdomain of the reserved asset domain so
                // DOM storage (localStorage/IndexedDB) is per-skill: on a single shared origin
                // any skill could read state another skill persisted. Subdomains of
                // androidplatform.net never resolve on the real network, same as the parent.
                val originHost = skillOriginHost(rootDir.name)
                // https://<skill-slug>-<hash>.appassets.androidplatform.net/skill/<relPath> —
                // intercepted by the asset loader and served from the skill root; never touches
                // the network.
                val skillUrl = "https://$originHost$SKILL_PATH$relPath"
                var triggered = false
                val assetLoader = WebViewAssetLoader.Builder()
                    .setDomain(originHost)
                    .addPathHandler(SKILL_PATH, htmlEntryHandler)
                    .build()
                val wv = WebView(context.applicationContext).apply {
                    @Suppress("SetJavaScriptEnabled")
                    settings.javaScriptEnabled = true
                    // File access is OFF: the page is now served from https via the asset loader,
                    // not file://, so these flags are no longer needed and would only re-open the
                    // app-private-file exfiltration path.
                    @Suppress("DEPRECATION")
                    settings.allowFileAccess = false
                    @Suppress("DEPRECATION")
                    settings.allowFileAccessFromFileURLs = false
                    @Suppress("DEPRECATION")
                    settings.allowUniversalAccessFromFileURLs = false
                    settings.cacheMode = WebSettings.LOAD_NO_CACHE
                    settings.domStorageEnabled = true           // localStorage for skills that store state
                    settings.javaScriptCanOpenWindowsAutomatically = false
                    // COMPATIBILITY (not ALWAYS_ALLOW): on the virtual https origin the WebView
                    // applies standard mixed-content rules. Skills hitting genuinely cross-origin
                    // https APIs (query-wikipedia → fetch) or CDN libs (qr-code → qrcodejs) still
                    // work via normal CORS; skills that relied on universal-access to bypass CORS
                    // must use a CORS-enabled endpoint.
                    settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                    layoutParams = ViewGroup.LayoutParams(1, 1)
                }
                wv.addJavascriptInterface(BridgeImpl(deferred), JS_INTERFACE_NAME)
                wv.webChromeClient = object : WebChromeClient() {
                    override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                        consoleMessage?.let {
                            Log.d(TAG, "[JS console] ${it.message()} (${it.sourceId()}:${it.lineNumber()})")
                        }
                        return true
                    }
                }
                wv.webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(
                        view: WebView?,
                        request: WebResourceRequest,
                    ): WebResourceResponse? {
                        val local = assetLoader.shouldInterceptRequest(request.url)
                        if (local != null) return local
                        // Network request from skill JS (Phase 6.3). When the skill declares
                        // allowed_hosts, every unlisted host is hard-refused HERE; without a
                        // declaration the previous passthrough behaviour is unchanged.
                        if (allowedHosts != null) {
                            val host = request.url.host?.lowercase()
                            if (host == null || host !in allowedHosts) {
                                Log.w(TAG, "allowed_hosts blocked request to ${host ?: request.url}")
                                return WebResourceResponse(
                                    "text/plain",
                                    "utf-8",
                                    403,
                                    "Blocked by allowed_hosts",
                                    emptyMap(),
                                    ByteArrayInputStream(
                                        "blocked: host not in allowed_hosts".toByteArray()
                                    ),
                                )
                            }
                        }
                        return null
                    }

                    // The app's WebViews share one renderer: the default (false) kills the app
                    // when it dies, whichever WebView caused it. The run fails instead, and the
                    // finally below destroys this WebView.
                    override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                        Log.w(TAG, "the skill's renderer is gone (crashed: ${detail.didCrash()})")
                        deferred.completeExceptionally(RendererGone())
                        return true
                    }

                    override fun shouldOverrideUrlLoading(
                        view: WebView?,
                        request: WebResourceRequest,
                    ): Boolean {
                        // Navigations bypass shouldInterceptRequest (URL-borne exfil). T8: only https,
                        // and with an allowlist only to the skill's own origin or a listed host.
                        val url = request.url
                        if (skillNavigationAllowed(url.scheme, url.host, originHost, allowedHosts)) return false
                        Log.w(TAG, "blocked a skill page's navigation to ${url.scheme}://${url.host}")
                        return true
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        // T8: the trigger hands over the data and the secret once, to the entry
                        // document (which alone carries the CSP and the prelude), never to a page
                        // the skill navigated to.
                        if (!skillTriggerDue(url, skillUrl, triggered)) return
                        triggered = true
                        Log.d(TAG, "page finished, evaluating trigger script: $url")
                        // The trigger waits up to 10s for the page's
                        // `ai_edge_gallery_get_result` to be defined, then invokes it and
                        // hands the result back via the JS bridge. JSONObject.quote escapes
                        // the data + secret strings safely.
                        val safeData = JSONObject.quote(data)
                        val safeSecret = JSONObject.quote(secret)
                        val script = """
                            (async function() {
                                var startTs = Date.now();
                                while (true) {
                                    if (typeof ai_edge_gallery_get_result === 'function') break;
                                    await new Promise(r => setTimeout(r, 100));
                                    if (Date.now() - startTs > 10000) {
                                        $JS_INTERFACE_NAME.onResultReady(JSON.stringify({error: "ai_edge_gallery_get_result not defined within 10s"}));
                                        return;
                                    }
                                }
                                try {
                                    var result = await ai_edge_gallery_get_result($safeData, $safeSecret);
                                    $JS_INTERFACE_NAME.onResultReady(typeof result === 'string' ? result : JSON.stringify(result));
                                } catch (e) {
                                    $JS_INTERFACE_NAME.onResultReady(JSON.stringify({error: "JS threw: " + (e && e.message ? e.message : String(e))}));
                                }
                            })();
                        """.trimIndent()
                        view?.evaluateJavascript(script, null)
                    }
                }
                webView = wv
                if (Logging.isDebugLoggingEnabled()) {
                    Log.d(TAG, "loading: $skillUrl (data=${data.take(80)}, secret=${if (secret.isNotEmpty()) "<set>" else "<empty>"})")
                }
                wv.loadUrl(skillUrl)

                // Suspend the calling coroutine until the bridge fires or timeout. We let the
                // 10s within-script wait above handle "page loaded but JS missing"; the outer
                // timeout is a hard wall on infinite loops or unresponsive scripts.
                val resultJson = withTimeout(timeoutMs) { deferred.await() }
                Result.Ok(parseResultJson(resultJson))
            } catch (_: TimeoutCancellationException) {
                Log.w(TAG, "JS skill execution timed out after ${timeoutMs}ms")
                Result.Err("script_timeout",
                    "JS skill execution exceeded ${timeoutMs}ms — check for infinite loops or unresponsive network calls")
            } catch (e: RendererGone) {
                Result.Err("renderer_gone", e.message.orEmpty())
            } catch (t: Throwable) {
                // A real cancellation (Stop, the turn ending) must end the caller too; turning it
                // into an error result let the turn carry on after the owner pressed Stop.
                if (t is kotlinx.coroutines.CancellationException) throw t
                Log.w(TAG, "JS skill execution failed", t)
                Result.Err("script_failed", "${t::class.simpleName}: ${t.message.orEmpty()}")
            } finally {
                runCatching { webView?.destroy() }
                    .onFailure { Log.w(TAG, "WebView.destroy failed", it) }
            }
        }
    }

    private fun parseResultJson(json: String): ParsedResult {
        val obj = runCatching { Json.parseToJsonElement(json).jsonObject }.onFailure { me.rerere.rikkahub.data.ai.tools.logReadbackFailure(it) }.getOrNull()
            ?: return ParsedResult(error = "JS skill returned non-JSON: $json")
        val errorRaw = obj["error"]?.jsonPrimitive?.contentOrNull
        val text = obj["result"]?.jsonPrimitive?.contentOrNull
        val imageBase64 = (obj["image"] as? JsonObject)?.get("base64")?.jsonPrimitive?.contentOrNull
        val webview = obj["webview"] as? JsonObject
        val webviewUrl = webview?.get("url")?.jsonPrimitive?.contentOrNull
        val webviewIframe = (webview?.get("iframe") as? JsonPrimitive)?.contentOrNull?.toBoolean() ?: true
        val aspectRatio = webview?.get("aspectRatio")?.let {
            runCatching { it.toString().toFloat() }.onFailure { me.rerere.rikkahub.data.ai.tools.logReadbackFailure(it) }.getOrNull()
        } ?: (4f / 3f)
        return ParsedResult(
            text = text,
            imageBase64 = imageBase64,
            webviewUrl = webviewUrl,
            webviewIframe = webviewIframe,
            webviewAspectRatio = aspectRatio,
            error = errorRaw,
        )
    }

    /** The skill page's renderer died (out of memory, or killed): the run fails with renderer_gone. */
    private class RendererGone : Exception("the skill's page stopped: its renderer ended (out of memory or killed)")

    /**
     * JS bridge object. The page calls `AiEdgeGallery.onResultReady(json)` to deliver the
     * skill result. We complete the deferred from the Android-bound thread (NOT main) since
     * @JavascriptInterface methods run on a binder thread; CompletableDeferred is safe.
     */
    private class BridgeImpl(private val target: CompletableDeferred<String>) {
        @JavascriptInterface
        fun onResultReady(json: String) {
            if (Logging.isDebugLoggingEnabled()) {
                Log.d(TAG, "JS bridge fired: ${json.take(120)}")
            }
            target.complete(json)
        }
    }

    companion object {
        private const val JS_INTERFACE_NAME = "AiEdgeGallery"
        // WebViewAssetLoader's default reserved domain; never resolves on the real network.
        private const val ASSET_DOMAIN = "appassets.androidplatform.net"
        private const val SKILL_PATH = "/skill/"
        private const val MAX_GUARD_INJECT_BYTES = 2L * 1024 * 1024
        const val DEFAULT_TIMEOUT_MS = 60_000L
        const val MAX_TIMEOUT_MS = 5 * 60_000L
        const val MAX_DATA_LENGTH = 64 * 1024  // 64KB cap on the data payload

        /**
         * Per-skill virtual origin host: `<slug>-<8 hex>.appassets.androidplatform.net`.
         * Deterministic per skill-directory name so a skill keeps its DOM storage across runs;
         * the hash keeps hosts distinct when two names sanitize to the same slug; the slug
         * keeps URLs readable in logs. Label stays within DNS limits (24 + 1 + 8 chars).
         */
        internal fun skillOriginHost(skillDirName: String): String {
            val slug = skillDirName.lowercase()
                .replace(Regex("[^a-z0-9]+"), "-")
                .trim('-')
                .take(24)
                .trimEnd('-')
                .ifEmpty { "skill" }
            val hash = java.security.MessageDigest.getInstance("SHA-256")
                .digest(skillDirName.toByteArray(Charsets.UTF_8))
                .take(4)
                .joinToString("") { "%02x".format(it) }
            return "$slug-$hash.$ASSET_DOMAIN"
        }
    }
}

/**
 * Persist the decoded image to app cache, return file:// URL the chat renderer can show.
 * Matches the existing UIMessagePart.Image(url) shape so the chat surface needs no changes.
 */
fun decodeBase64ImageToCacheFile(context: Context, base64: String): File? = runCatching {
    val cleanBase64 = base64.substringAfter(",")  // strip data:image/...;base64, prefix if any
    val bytes = android.util.Base64.decode(cleanBase64, android.util.Base64.DEFAULT)
    val outDir = File(context.cacheDir, "skill_results").also { it.mkdirs() }
    val out = File(outDir, "${UUID.randomUUID()}.png")
    out.writeBytes(bytes)
    out
}.getOrNull()

/**
 * T8: whether a skill page may navigate to a URL of [scheme] and [host]. Never off https (a
 * `data:` page would get the trigger without the entry document's CSP and prelude), and with an
 * allowlist only to the skill's own origin ([originHost]) or a listed host.
 */
internal fun skillNavigationAllowed(scheme: String?, host: String?, originHost: String, allowedHosts: Set<String>?): Boolean {
    if (!scheme.equals("https", ignoreCase = true)) return false
    if (allowedHosts == null) return true
    val name = host?.lowercase() ?: return false
    return name == originHost || name in allowedHosts
}

/** T8: whether the page that finished at [url] gets the trigger: only the entry document [entryUrl], and only once. */
internal fun skillTriggerDue(url: String?, entryUrl: String, alreadyTriggered: Boolean): Boolean =
    !alreadyTriggered && url == entryUrl

/**
 * Parse the optional `allowed_hosts:` frontmatter key from a SKILL.md body. Accepts an
 * inline list (`allowed_hosts: api.example.com, cdn.example.com` or `["a", "b"]`) or a
 * YAML block list. Returns null when absent/empty (no restriction declared).
 *
 * Enforcement lives in [JsSkillRunner.runScript]: a declared list refuses every request
 * whose host is not listed; when a skill receives a secret the caller (RunJsTool)
 * requires the list to exist at all.
 */
internal fun parseAllowedHosts(markdown: String): Set<String>? {
    if (!markdown.startsWith("---")) return null
    val end = markdown.indexOf("\n---", 3).takeIf { it >= 0 } ?: return null
    val lines = markdown.substring(0, end).split("\n")
    val hosts = mutableSetOf<String>()
    for ((i, rawLine) in lines.withIndex()) {
        val line = rawLine.trimEnd('\r').trim()
        val match = Regex("^allowed_hosts\\s*:\\s*(.*)$").find(line) ?: continue
        val inline = match.groupValues[1].trim()
        if (inline.isNotEmpty()) {
            inline.removeSurrounding("[", "]")
                .split(',', ' ')
                .map { it.trim().trim('"', '\'').lowercase() }
                .filterTo(hosts) { it.isNotEmpty() }
        } else {
            var j = i + 1
            while (j < lines.size) {
                val item = lines[j].trimEnd('\r').trim()
                if (!item.startsWith("- ")) break
                val host = item.removePrefix("- ").trim().trim('"', '\'').lowercase()
                if (host.isNotEmpty()) hosts += host
                j++
            }
        }
        break
    }
    return hosts.takeIf { it.isNotEmpty() }
}

/**
 * Content-Security-Policy for a skill entry document when allowed_hosts
 * is declared. `connect-src` is the credential boundary: Android WebView does not route
 * WebSocket handshakes through shouldInterceptRequest, so the URL interceptor alone
 * cannot see them. Sub-resource loads stay permissive - they ARE intercepted. Returns
 * null when no allowlist is in force (previous behaviour preserved).
 */
internal fun allowedHostsCsp(allowedHosts: Set<String>?): String? {
    if (allowedHosts == null || allowedHosts.isEmpty()) return null
    val hosts = allowedHosts.sorted()
    val connect = hosts.joinToString(" ") { "http://$it https://$it wss://$it" }
    val navigate = hosts.joinToString(" ") { "http://$it https://$it" }
    return "default-src 'none'; " +
        "script-src 'unsafe-inline' 'self' https:; " +
        "style-src 'unsafe-inline' 'self' https:; " +
        "img-src 'self' data: blob: https: http:; " +
        "font-src 'self' data: https:; " +
        "media-src 'self' blob: https:; " +
        "connect-src $connect; " +
        "form-action $navigate; " +
        "base-uri 'none'; object-src 'none'; frame-src 'none'; worker-src 'none'"
}

/**
 * Prelude injected right after `<head ...>` (or prepended when there is no
 * head) that removes the non-interceptable network constructors when an allowlist is in
 * force. defineProperty (not delete) so a skill cannot restore them via assignment.
 * Passthrough when [allowedHosts] is null or empty.
 */
internal fun injectAllowedHostsGuard(html: String, allowedHosts: Set<String>?): String {
    if (allowedHosts == null || allowedHosts.isEmpty()) return html
    // WebRTC (ICE/STUN) and DNS prefetch also leave the device without passing the request
    // interceptor, so a secret could ride out in a candidate or a looked-up host name.
    val prelude = me.rerere.rikkahub.utils.WEB_SINK_GUARD
    val head = Regex("<head[^>]*>", RegexOption.IGNORE_CASE).find(html)
    return if (head != null) {
        html.substring(0, head.range.last + 1) + prelude + html.substring(head.range.last + 1)
    } else {
        prelude + html
    }
}
