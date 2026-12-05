package me.rerere.rikkahub.data.documents

import android.annotation.SuppressLint
import android.content.Context
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.print.PrintAttributes
import android.util.Log
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import me.rerere.rikkahub.R
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.URI
import java.net.URISyntaxException
import java.util.Base64

private const val TAG = "DocEngine"

/** The engine's own origin: a reserved asset domain that never resolves on the network. */
internal const val DOC_ENGINE_HOST = "axon-docs.appassets.androidplatform.net"
internal const val DOC_ENGINE_URL = "https://$DOC_ENGINE_HOST/engine/engine.html"

/**
 * The engine page's policy: its own scripts only (no inline script, so nothing the model writes
 * into a document can run), styles inline for KaTeX and Mermaid, images and fonts from itself or
 * `data:`/`blob:`, and no connection anywhere.
 */
internal const val DOC_ENGINE_CSP = "default-src 'self' data: blob:; " +
    "script-src 'self'; " +
    "style-src 'self' 'unsafe-inline'; " +
    "connect-src 'none'; " +
    "form-action 'none'; " +
    "base-uri 'none'; " +
    "object-src 'none'; " +
    "frame-src 'none'; " +
    "worker-src 'none'"

/** The largest file the page may hand back. */
internal const val DOC_ENGINE_MAX_OUTPUT_BYTES = 25L * 1024 * 1024

/** What the engine serves for a request: an asset, one of the app's fonts, the sink guard, or nothing. */
internal sealed interface DocEngineRoute {
    data class Asset(val assetPath: String, val mime: String) : DocEngineRoute
    data class Font(val name: String) : DocEngineRoute
    data object Guard : DocEngineRoute
}

private val ENGINE_FILES = setOf("engine.html", "engine.js", "doc.css", "docx.iife.js", "pptxgen.bundle.js", "exceljs.min.js")
private val LIB_FILES = mapOf(
    "markdown-preview.js" to "html/vendor/markdown-preview.js",
    "mermaid.min.js" to "html/mermaid.min.js",
    "chart.umd.js" to "default-skills/mood-tracker/assets/chart.umd.js",
    "katex/katex.min.css" to "html/vendor/katex/katex.min.css",
)
private val KATEX_FONT = Regex("[A-Za-z0-9_-]+\\.(woff2|woff|ttf)")
private val FONT_FILES = setOf("inter.ttf", "serif.ttf", "mono.ttf")

/**
 * The engine's request policy: only its own https origin, only the listed files (the engine, its
 * libraries, KaTeX's CSS and fonts, the app's three fonts). Anything else (another host, another
 * scheme, another path, a `..`) is null: the client answers 403 and nothing reaches the network.
 */
internal fun docEngineRoute(url: String): DocEngineRoute? {
    val uri = try {
        URI(url.trim())
    } catch (_: URISyntaxException) {
        return null
    }
    if (uri.scheme?.lowercase() != "https") return null
    if (uri.host?.lowercase() != DOC_ENGINE_HOST || uri.port != -1 || uri.rawUserInfo != null) return null
    val path = uri.path ?: return null
    if (path.contains("..") || path.contains("//") || path.contains('\\')) return null
    return when {
        path == "/engine/guard.js" -> DocEngineRoute.Guard
        path.startsWith("/engine/") -> path.removePrefix("/engine/").takeIf { it in ENGINE_FILES }
            ?.let { DocEngineRoute.Asset("html/doc-engine/$it", mimeOf(it)) }
        path.startsWith("/lib/katex/fonts/") -> path.removePrefix("/lib/katex/fonts/").takeIf { KATEX_FONT.matches(it) }
            ?.let { DocEngineRoute.Asset("html/vendor/katex/fonts/$it", mimeOf(it)) }
        path.startsWith("/lib/") -> LIB_FILES[path.removePrefix("/lib/")]?.let { DocEngineRoute.Asset(it, mimeOf(it)) }
        path.startsWith("/fonts/") -> path.removePrefix("/fonts/").takeIf { it in FONT_FILES }?.let { DocEngineRoute.Font(it) }
        else -> null
    }
}

private fun mimeOf(name: String): String = when (name.substringAfterLast('.').lowercase()) {
    "html" -> "text/html"
    "js" -> "text/javascript"
    "css" -> "text/css"
    "woff2" -> "font/woff2"
    "woff" -> "font/woff"
    "ttf" -> "font/ttf"
    else -> "application/octet-stream"
}

/** A failure the tool reports with a stable code and plain words. */
class DocEngineException(val code: String, message: String) : Exception(message)

/** Failure codes engine.js may name as the prefix of its error message. */
private val PAGE_ERROR_CODES = listOf("too_many_diagrams")

/**
 * Collects what the page delivers: base64 chunks in order (seq 0, 1, 2 ...), the last one marked.
 * More than [maxBytes] decoded, a chunk out of order or bad base64 fails the job; seq -1 is the
 * page's own error message.
 */
internal class DocChunkCollector(private val maxBytes: Long = DOC_ENGINE_MAX_OUTPUT_BYTES) {
    private val out = ByteArrayOutputStream()
    private var next = 0
    var failure: DocEngineException? = null
        private set
    var finished = false
        private set

    /** Ends the job with [code] (the renderer died, say) unless it already ended. */
    @Synchronized
    fun fail(code: String, message: String) {
        if (!finished && failure == null) failure = DocEngineException(code, message)
    }

    /** True once the job is over (finished or failed). */
    @Synchronized
    fun accept(seq: Int, chunk: String, last: Boolean): Boolean {
        if (finished || failure != null) return true
        if (seq < 0) {
            val text = chunk.take(600)
            // A cap the page enforces names itself ("too_many_diagrams: ..."); anything else is engine_error.
            val code = PAGE_ERROR_CODES.firstOrNull { text.startsWith("$it:") }
            failure = if (code != null) {
                DocEngineException(code, text.removePrefix("$code:").trim())
            } else {
                DocEngineException("engine_error", text)
            }
            return true
        }
        if (seq != next) {
            failure = DocEngineException("bridge_error", "chunk $seq arrived, $next expected")
            return true
        }
        next++
        if (chunk.isNotEmpty()) {
            if (out.size() + chunk.length / 4L * 3 > maxBytes + 3) {
                failure = DocEngineException("too_large", "the file is larger than ${maxBytes / 1024 / 1024} MB")
                return true
            }
            val bytes = try {
                Base64.getDecoder().decode(chunk)
            } catch (e: IllegalArgumentException) {
                failure = DocEngineException("bridge_error", "chunk $seq is not base64")
                return true
            }
            if (out.size() + bytes.size > maxBytes) {
                failure = DocEngineException("too_large", "the file is larger than ${maxBytes / 1024 / 1024} MB")
                return true
            }
            out.write(bytes)
        }
        if (last) finished = true
        return finished
    }

    @Synchronized
    fun bytes(): ByteArray = out.toByteArray()
}

/** Makes document bytes from a job spec. The real one is [DocEngine]; tests hand in a fake. */
interface DocumentRenderer {
    /** [specJson] for the page (its `kind` matches [format]); the finished file's bytes. */
    suspend fun render(format: DocFormat, specJson: String, title: String): ByteArray

    /** Each formula as KaTeX MathML, for exports; null where it could not be read. */
    suspend fun mathMl(spans: List<MathSpan>): List<String?> = spans.map { null }
}

/**
 * The offline document engine: an offscreen WebView set up like the JS skill runner, loading
 * `engine.html` from its own origin through the asset policy above. File and content access are
 * off, the CSP allows no connection, the request interceptor answers 403 to everything but the
 * engine's files, every navigation is dropped, and the sink guard runs before any page script.
 * One job at a time; each gets a fresh WebView that is destroyed after.
 */
class DocEngine(private val context: Context) : DocumentRenderer {
    private val mutex = Mutex()

    override suspend fun render(format: DocFormat, specJson: String, title: String): ByteArray = mutex.withLock {
        withContext(Dispatchers.Main) { runJob(format, specJson, title) }
    }

    override suspend fun mathMl(spans: List<MathSpan>): List<String?> {
        if (spans.isEmpty()) return emptyList()
        val spec = kotlinx.serialization.json.buildJsonObject {
            put("kind", kotlinx.serialization.json.JsonPrimitive("mathml"))
            put("tex", kotlinx.serialization.json.buildJsonArray {
                spans.take(MAX_MATH_SPANS).forEach { span ->
                    add(kotlinx.serialization.json.buildJsonObject {
                        put("tex", kotlinx.serialization.json.JsonPrimitive(span.tex))
                        put("display", kotlinx.serialization.json.JsonPrimitive(span.display))
                    })
                }
            })
        }
        val bytes = mutex.withLock { withContext(Dispatchers.Main) { runJob(null, spec.toString(), "") } }
        val array = try {
            kotlinx.serialization.json.Json.parseToJsonElement(bytes.decodeToString()) as? kotlinx.serialization.json.JsonArray
        } catch (e: kotlinx.serialization.SerializationException) {
            throw DocEngineException("engine_error", "the formulas came back unreadable: ${e.message}")
        } ?: throw DocEngineException("engine_error", "the formulas came back unreadable")
        val rendered = array.map { (it as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { p -> p.isString }?.content }
        return spans.indices.map { rendered.getOrNull(it) }
    }

    @SuppressLint("SetJavaScriptEnabled")
    /** [format] null: a data job (MathML), whose bytes are the page's own answer. */
    private suspend fun runJob(format: DocFormat?, specJson: String, title: String): ByteArray {
        val collector = DocChunkCollector()
        val done = CompletableDeferred<Unit>()
        var webView: WebView? = null
        try {
            val wv = WebView(context.applicationContext)
            webView = wv
            wv.settings.apply {
                javaScriptEnabled = true
                @Suppress("DEPRECATION")
                allowFileAccess = false
                @Suppress("DEPRECATION")
                allowFileAccessFromFileURLs = false
                @Suppress("DEPRECATION")
                allowUniversalAccessFromFileURLs = false
                allowContentAccess = false
                domStorageEnabled = false
                databaseEnabled = false
                cacheMode = WebSettings.LOAD_NO_CACHE
                javaScriptCanOpenWindowsAutomatically = false
                setSupportMultipleWindows(false)
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                offscreenPreRaster = true
            }
            if (androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.DOCUMENT_START_SCRIPT)) {
                androidx.webkit.WebViewCompat.addDocumentStartJavaScript(wv, me.rerere.rikkahub.utils.WEB_SINK_GUARD_JS, setOf("*"))
            }
            wv.addJavascriptInterface(Bridge(collector, done), BRIDGE_NAME)
            wv.webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                    Log.d(TAG, "[page] ${message.messageLevel()} ${message.message().take(300)}")
                    return true
                }
            }
            wv.webViewClient = EngineClient(context.applicationContext, specJson, collector, done)
            // An A4 page at 96 dpi: charts and diagrams lay out at print width.
            wv.measure(PAGE_WIDTH_PX, PAGE_HEIGHT_PX)
            wv.layout(0, 0, PAGE_WIDTH_PX, PAGE_HEIGHT_PX)
            wv.loadUrl(DOC_ENGINE_URL)
            withTimeout(TIMEOUT_MS) { done.await() }
            collector.failure?.let { throw it }
            return if (format == DocFormat.PDF) printWebViewToPdf(context, wv, title, TIMEOUT_MS) else collector.bytes()
        } catch (_: TimeoutCancellationException) {
            throw DocEngineException("timeout", "the document engine did not finish within ${TIMEOUT_MS / 1000} s")
        } finally {
            webView?.let { wv ->
                runCatching { wv.stopLoading(); wv.removeJavascriptInterface(BRIDGE_NAME); wv.destroy() }
                    .onFailure { Log.w(TAG, "WebView teardown failed", it) }
            }
        }
    }

    private class Bridge(private val collector: DocChunkCollector, private val done: CompletableDeferred<Unit>) {
        @JavascriptInterface
        fun deliver(seq: Int, b64chunk: String, last: Boolean) {
            if (collector.accept(seq, b64chunk, last)) done.complete(Unit)
        }
    }

    private class EngineClient(
        private val context: Context,
        private val specJson: String,
        private val collector: DocChunkCollector,
        private val done: CompletableDeferred<Unit>,
    ) : WebViewClient() {
        private var started = false

        // The default (false) kills the whole app when the renderer dies (out of memory on a huge
        // document): the job fails instead, and runJob destroys this WebView.
        override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
            Log.w(TAG, "the engine's renderer is gone (crashed: ${detail.didCrash()})")
            collector.fail("engine_crashed", "the document engine stopped (the document may be too large); try a smaller one")
            done.complete(Unit)
            return true
        }

        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse =
            serve(context, request.url.toString())

        // Nothing but the engine page itself is ever loaded: every navigation is dropped.
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            Log.w(TAG, "navigation dropped")
            return true
        }

        override fun onPageFinished(view: WebView, url: String?) {
            super.onPageFinished(view, url)
            if (started || url != DOC_ENGINE_URL) return
            started = true
            view.evaluateJavascript("window.axonDocBuild($specJson);", null)
        }
    }

    companion object {
        private const val BRIDGE_NAME = "AxonDocBridge"
        private const val TIMEOUT_MS = 90_000L
        private const val MAX_MATH_SPANS = 500
        private const val PAGE_WIDTH_PX = 794
        private const val PAGE_HEIGHT_PX = 1123

        /** The engine's answer to [url]: its file, or 403 with nothing loaded. */
        internal fun serve(context: Context, url: String): WebResourceResponse {
            val route = docEngineRoute(url) ?: return forbidden()
            val stream: InputStream = when (route) {
                is DocEngineRoute.Guard -> ByteArrayInputStream(me.rerere.rikkahub.utils.WEB_SINK_GUARD_JS.toByteArray())
                is DocEngineRoute.Font -> try {
                    context.resources.openRawResource(fontResource(route.name))
                } catch (e: android.content.res.Resources.NotFoundException) {
                    Log.w(TAG, "font ${route.name} missing", e)
                    return forbidden()
                }
                is DocEngineRoute.Asset -> try {
                    context.assets.open(route.assetPath)
                } catch (e: java.io.IOException) {
                    Log.w(TAG, "asset ${route.assetPath} missing", e)
                    return forbidden()
                }
            }
            val mime = when (route) {
                is DocEngineRoute.Guard -> "text/javascript"
                is DocEngineRoute.Font -> "font/ttf"
                is DocEngineRoute.Asset -> route.mime
            }
            val headers = mutableMapOf("Cache-Control" to "no-store")
            if (mime == "text/html") headers["Content-Security-Policy"] = DOC_ENGINE_CSP
            val encoding = if (mime.startsWith("text/")) "utf-8" else null
            return WebResourceResponse(mime, encoding, 200, "OK", headers, stream)
        }

        private fun fontResource(name: String): Int = when (name) {
            "inter.ttf" -> R.font.inter_variable
            "serif.ttf" -> R.font.source_serif4_variable
            else -> R.font.jetbrains_mono
        }

        private fun forbidden() = WebResourceResponse(
            "text/plain",
            "utf-8",
            403,
            "Forbidden",
            emptyMap(),
            ByteArrayInputStream(ByteArray(0)),
        )
    }
}

/**
 * [webView]'s page printed to PDF bytes through the print framework, straight to a file, with no
 * dialog (A4, 300 dpi, no margins: the page's @page rules apply). The document engine and "Save as
 * PDF" on a reply or artifact both use it. Called on the main thread: only the adapter calls run
 * there; the temp file, its descriptor and reading the PDF back run on the IO dispatcher.
 */
internal suspend fun printWebViewToPdf(context: Context, webView: WebView, title: String, timeoutMs: Long = 90_000L): ByteArray {
    val file = withContext(Dispatchers.IO) { File.createTempFile("doc-", ".pdf", context.cacheDir) }
    try {
        val result = CompletableDeferred<String?>()
        val pfd = withContext(Dispatchers.IO) {
            ParcelFileDescriptor.open(
                file,
                ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE,
            )
        }
        val signal = CancellationSignal()
        try {
            val attributes = PrintAttributes.Builder()
                .setMediaSize(PrintAttributes.MediaSize.ISO_A4)
                .setResolution(PrintAttributes.Resolution("pdf", "pdf", 300, 300))
                .setMinMargins(PrintAttributes.Margins.NO_MARGINS)
                .setColorMode(PrintAttributes.COLOR_MODE_COLOR)
                .build()
            android.print.AxonPdfPrinter.print(
                webView.createPrintDocumentAdapter(title.ifBlank { "Document" }),
                attributes,
                pfd,
                signal,
            ) { error -> result.complete(error) }
            val error = try {
                withTimeout(timeoutMs) { result.await() }
            } catch (e: TimeoutCancellationException) {
                signal.cancel()
                throw e
            }
            if (error != null) throw DocEngineException("print_failed", error)
        } finally {
            runCatching { pfd.close() }.onFailure { Log.w(TAG, "closing the PDF descriptor failed", it) }
        }
        val bytes = withContext(Dispatchers.IO) { file.readBytes() }
        if (bytes.size < 5 || bytes.copyOf(5).decodeToString() != "%PDF-") {
            throw DocEngineException("print_failed", "the print framework wrote no PDF")
        }
        return bytes
    } finally {
        withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { file.delete() }
    }
}
