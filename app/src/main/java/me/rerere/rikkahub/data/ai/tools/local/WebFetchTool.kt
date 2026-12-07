package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import androidx.annotation.VisibleForTesting
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.net.EgressPolicy
import me.rerere.rikkahub.data.ai.net.FilledSecrets
import me.rerere.rikkahub.data.ai.net.ReaderAgent
import me.rerere.rikkahub.data.datastore.secure.HttpKeyLookup
import me.rerere.rikkahub.data.ai.net.PageReader
import me.rerere.rikkahub.data.ai.net.hostIsBlockedLiteral
import me.rerere.rikkahub.data.ai.net.withEgressGuard
import me.rerere.document.PdfParser
import me.rerere.search.extract.ExtractMode
import me.rerere.search.extract.WebExtractor
import me.rerere.search.net.decodeBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.IOException

private const val WEB_FETCH_TIMEOUT_MS = 30_000L
internal const val WEB_FETCH_BODY_CAP = 8 * 1024  // 8 KB

private const val BLOCKED_RECOVERY =
    "This tool refuses private, loopback and link-local addresses. Use a public URL, or ask the user to add " +
        "their server to Settings › Network › My servers (reachable only in a chat they are in, never in a job)."

/**
 * The paragraph web_fetch's description gets when this run may reach his own servers: their
 * names, so the model uses them instead of guessing. Nothing in a run that may not.
 */
internal fun webFetchServersDescription(egress: EgressPolicy): String {
    val listed = egress.listed
    if (listed.isEmpty()) return ""
    return " The user's own servers, reachable from this chat (redirects only between them): " +
        listed.joinToString(", ") + "."
}

/** Cap for extracted prose. Higher than the raw cap because prose is all signal. */
internal const val WEB_FETCH_EXTRACT_CAP = 32 * 1024

internal enum class FetchExtract { RAW, ARTICLE, TEXT, LINKS, METADATA }

internal fun parseExtractModeOrNull(raw: String?): FetchExtract? = when (raw?.trim()?.lowercase()) {
    null, "", "raw" -> FetchExtract.RAW
    "article" -> FetchExtract.ARTICLE
    "text" -> FetchExtract.TEXT
    "links" -> FetchExtract.LINKS
    "metadata" -> FetchExtract.METADATA
    else -> null
}

internal fun parseExtractMode(raw: String?): FetchExtract =
    parseExtractModeOrNull(raw) ?: FetchExtract.RAW

private fun FetchExtract.toExtractMode(): ExtractMode = when (this) {
    FetchExtract.ARTICLE -> ExtractMode.ARTICLE
    FetchExtract.TEXT -> ExtractMode.TEXT
    FetchExtract.LINKS -> ExtractMode.LINKS
    FetchExtract.METADATA -> ExtractMode.METADATA
    FetchExtract.RAW -> ExtractMode.TEXT // unreachable; RAW never reaches the extractor
}

/**
 * Build the response envelope for an extraction-mode fetch. An extraction that yields no
 * text is an error, not a 200 with an empty string: a silent empty body is exactly how a
 * caller ends up believing it read a page it never read.
 *
 * [bodyTruncated] means the raw HTML itself hit the read cap before it was fully read; it
 * forces `truncated` true (and surfaces `body_truncated`) so a partial read is never
 * reported as a complete one, even when the extracted-text window was not exhausted.
 */
internal fun buildExtractEnvelope(
    status: Int,
    ok: Boolean,
    finalUrl: String,
    html: String,
    contentType: String?,
    mode: FetchExtract,
    maxChars: Int,
    startIndex: Int,
    bodyTruncated: Boolean,
    headers: Map<String, String>?,
): String {
    val page = WebExtractor.extract(
        html = html,
        baseUrl = finalUrl,
        mode = mode.toExtractMode(),
        maxChars = maxChars,
        startIndex = startIndex,
    )

    // A non-2xx body is an error page, not article text. The old envelope
    // ran readability over it and returned the result as `text` next to ok=false, so a model
    // reading `text` quoted a 404 page as if it were the source. Keep a short, labelled hint
    // instead; the full body stays available through extract_mode='raw'.
    if (!ok) {
        return buildJsonObject {
            put("status", status)
            put("ok", false)
            put("final_url", finalUrl)
            put("error", "http_error")
            put(
                "detail",
                "The server answered HTTP $status; the body is an error page, not article text.",
            )
            val hint = page.text.trim().take(400)
            if (hint.isNotEmpty()) put("error_body_hint", hint)
            put(
                "recovery",
                "Check the URL or retry later. Use extract_mode='raw' to inspect the full " +
                    "error body.",
            )
        }.toString()
    }

    val nothingUseful = mode != FetchExtract.METADATA &&
        mode != FetchExtract.LINKS &&
        page.text.isBlank() &&
        startIndex == 0

    if (nothingUseful) {
        return buildJsonObject {
            put("error", "empty_extraction")
            put("status", status)
            put("final_url", finalUrl)
            put(
                "detail",
                "The page was fetched but no article text could be extracted from it.",
            )
            put(
                "recovery",
                "For JavaScript-heavy pages retry with web_extract(render=true) to render " +
                    "the page on-device, or drive it with browser_open + browser_get_text. " +
                    "Use extract_mode='raw' to inspect the markup instead.",
            )
        }.toString()
    }

    return buildJsonObject {
        put("status", status)
        put("ok", ok)
        put("final_url", finalUrl)
        put("extract_mode", mode.name.lowercase())
        page.title?.let { put("title", it) }
        page.siteName?.let { put("site_name", it) }
        page.description?.let { put("description", it) }
        page.language?.let { put("language", it) }
        if (mode == FetchExtract.LINKS) {
            put("links", buildJsonArray {
                page.links.forEach { link ->
                    add(buildJsonObject {
                        put("href", link.href)
                        put("text", link.text)
                    })
                }
            })
        } else {
            put("text", page.text)
        }
        put("truncated", page.truncated || bodyTruncated)
        put("body_truncated", bodyTruncated)
        page.nextStartIndex?.let { put("next_start_index", it) }
        headers?.let { h ->
            put("headers", buildJsonObject { h.forEach { (k, v) -> put(k, v) } })
        }
    }.toString()
}

/**
 * Envelope for a raw body, windowed by [maxChars] / [startIndex] like the other modes, with
 * truncated + next_start_index so a long body can be paged. [bodyTruncated] means the read
 * itself stopped at its byte cap.
 */
internal fun buildRawEnvelope(
    status: Int,
    ok: Boolean,
    finalUrl: String,
    body: String,
    maxChars: Int,
    startIndex: Int,
    bodyTruncated: Boolean,
    headers: Map<String, String>?,
): String {
    val start = startIndex.coerceIn(0, body.length)
    val end = (start + maxChars.coerceAtLeast(1)).coerceAtMost(body.length)
    val more = end < body.length
    return buildJsonObject {
        put("status", status)
        put("ok", ok)
        put("final_url", finalUrl)
        put("extract_mode", "raw")
        put("body", body.substring(start, end))
        put("truncated", more || bodyTruncated)
        if (more) put("next_start_index", end)
        put("body_truncated", bodyTruncated)
        headers?.let { h ->
            put("headers", buildJsonObject { h.forEach { (k, v) -> put(k, v) } })
        }
    }.toString()
}

/** `application/json`, `text/json`, or any `+json` type (`application/problem+json`, `application/ld+json`). */
internal fun isJsonContentType(contentType: String?): Boolean {
    val type = contentType?.substringBefore(';')?.trim()?.lowercase() ?: return false
    return type == "application/json" || type == "text/json" || type.endsWith("+json")
}

/**
 * Bytes a raw read must fetch to reach the window [startIndex, startIndex + maxChars): up to four
 * bytes per character, never less than the old 8 KB, never more than the extraction modes read.
 */
internal fun rawReadByteCap(startIndex: Int, maxChars: Int): Int =
    ((startIndex.toLong() + maxChars) * 4)
        .coerceIn(WEB_FETCH_BODY_CAP.toLong(), WEB_FETCH_EXTRACT_CAP * 8L)
        .toInt()

/**
 * Envelope for a PDF body: the tools parse PDFs to text via mupdf instead of feeding the
 * HTML extractor (audit S1). `document: "pdf"` marks the source so callers can tell.
 * The PDF path used to ignore max_chars/start_index (the HTML path
 * honors both), so a long PDF came back whole and could not be paged; the same window
 * semantics + truncated/next_start_index reporting now apply here.
 */
internal fun buildPdfEnvelope(
    status: Int,
    ok: Boolean,
    finalUrl: String,
    mode: FetchExtract,
    text: String,
    maxChars: Int,
    startIndex: Int,
    bodyTruncated: Boolean,
    headers: Map<String, String>?,
): String {
    val start = startIndex.coerceIn(0, text.length)
    val end = (start + maxChars.coerceAtLeast(1)).coerceAtMost(text.length)
    val window = text.substring(start, end)
    val more = end < text.length
    return buildJsonObject {
        put("status", status)
        put("ok", ok)
        put("final_url", finalUrl)
        put("extract_mode", mode.name.lowercase())
        put("document", "pdf")
        put("text", window)
        put("truncated", more || bodyTruncated)
        if (more) put("next_start_index", end)
        headers?.let { h ->
            put("headers", buildJsonObject { h.forEach { (k, v) -> put(k, v) } })
        }
    }.toString()
}

/**
 * A PDF with no extractable text (scanned pages) is an error, not a 200 with an empty
 * string — the same loudness rule the HTML extractor already follows.
 */
internal fun buildPdfEmptyEnvelope(status: Int, finalUrl: String): String = buildJsonObject {
    put("error", "empty_extraction")
    put("status", status)
    put("final_url", finalUrl)
    put(
        "detail",
        "The response was a PDF but no text could be extracted from it " +
            "(a scanned document has no text layer).",
    )
    put("recovery", "Open the PDF in a viewer, or provide a text version of the document.")
}.toString()

/**
 * A PDF that hit the byte cap and then failed to parse failed because of
 * SIZE, not because it is scanned: say so, or the recovery hint is a lie.
 */
internal fun buildPdfCappedEnvelope(status: Int, finalUrl: String): String = buildJsonObject {
    put("error", "pdf_over_byte_cap")
    put("status", status)
    put("final_url", finalUrl)
    put(
        "detail",
        "The PDF is larger than the ${PageReader.PDF_BYTE_CAP / (1024 * 1024)} MiB read cap, " +
            "so it was not parsed.",
    )
    put("recovery", "Download the PDF directly, or use a smaller/text version of the document.")
}.toString()

/** web_fetch's methods. GET and HEAD read; the rest write ([webFetchWrites]). */
internal val WEB_FETCH_METHODS = listOf("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE")

private val WEB_FETCH_READ_METHODS = setOf("GET", "HEAD")

/** The method a web_fetch call names, upper case; GET when it names none. */
internal fun webFetchMethod(args: JsonObject?): String =
    (args?.get("method") as? JsonPrimitive)?.contentOrNull?.trim()?.uppercase()?.takeIf { it.isNotEmpty() } ?: "GET"

/**
 * True when a web_fetch call writes: any method but GET and HEAD. A write runs only in a run he is
 * present for, counts as outward (OutwardActions), and a chat grant never covers it.
 */
internal fun webFetchWrites(args: JsonObject?): Boolean = webFetchMethod(args) !in WEB_FETCH_READ_METHODS

/**
 * Lightweight HTTP tool (GET, HEAD, POST, PUT, PATCH, DELETE) so workflows / the LLM can fetch a URL
 * without driving the full in-app browser or shelling out to Termux+curl. Backed by the DI
 * [OkHttpClient] singleton (already NetworkChangeMonitor-registered), rebuilt per call with
 * [withEgressGuard] so private / loopback / link-local targets are refused, whether named by
 * hostname or IP literal, on every redirect hop (his listed servers aside, see [EgressPolicy]).
 * 30 s hard timeout via [withTimeoutOrNull]. Optionally extracts readable content instead of raw
 * body. PDF bodies are detected by content type or %PDF- magic and parsed to text via mupdf
 * ([PageReader.pdfText]).
 */
fun webFetchTool(
    client: OkHttpClient,
    tempDir: File? = null,
    pdfParser: (File) -> String? = { PdfParser.parserPdf(it) },
    userAgent: String = ReaderAgent.DEFAULT,
    /**
     * False unless he is present (an in-app chat or his Telegram chat): a write method (POST, PUT,
     * PATCH, DELETE) sends a model-authored request to a server.
     */
    allowWrite: Boolean = true,
    /** Settings › Keys, for `{{key:NAME}}` (see WebFetchKeys.kt). Null: no keys. */
    keys: HttpKeyLookup? = null,
    /** Which calls may fill [keys] (an unattended run: only its pinned call; see webFetchKeyedCallGate). */
    keyedCallAllowed: (JsonElement) -> Boolean = { true },
    /** The private addresses this run may reach: his listed servers in a run he is present for (egressPolicyFor). */
    egress: EgressPolicy = EgressPolicy.PUBLIC_ONLY,
): Tool = webFetchTool(
    client, tempDir, pdfParser, userAgent, allowWrite, keys,
    egressGuard = { guarded, policy -> guarded.withEgressGuard(policy) },
    keyedCallAllowed, egress,
)

/**
 * The same tool with the private-address guard swapped: module-internal and with no default, so
 * only tests (reaching a loopback server) can drop the guard; production callers get the public
 * overload, which always applies [withEgressGuard] with the call's [EgressPolicy].
 */
@VisibleForTesting
internal fun webFetchTool(
    client: OkHttpClient,
    tempDir: File? = null,
    pdfParser: (File) -> String? = { PdfParser.parserPdf(it) },
    userAgent: String = ReaderAgent.DEFAULT,
    allowWrite: Boolean = true,
    keys: HttpKeyLookup? = null,
    egressGuard: (OkHttpClient, EgressPolicy) -> OkHttpClient,
    keyedCallAllowed: (JsonElement) -> Boolean = { true },
    egress: EgressPolicy = EgressPolicy.PUBLIC_ONLY,
): Tool = Tool(
    name = "web_fetch",
    description = """
        Fetch a URL over HTTP(S) and optionally extract readable content from it.
        extract_mode: 'raw' (default, unprocessed body), 'article' (main prose, use this to
        read a page), 'text' (all body text), 'links', or 'metadata'. Raw returns markup that
        is mostly not content, so pass 'article' when you want to read a page. max_chars caps
        the returned text (default 32768 when extracting or for a raw JSON answer, 8192 for other
        raw bodies); when truncated=true
        pass next_start_index back as start_index to continue. method is GET (default), HEAD,
        POST, PUT, PATCH or DELETE; the last four change something on the server, run only while
        the user is in the chat, and ask for approval each time unless YOLO is on (a chat grant
        covers only GET and HEAD; under YOLO a write asks once after outside text came in).
        Response headers are omitted unless
        include_headers=true (HEAD includes them). PDF bodies (by content
        type or %PDF- magic) are parsed to text and marked with document:"pdf". Private, loopback and
        link-local addresses are refused, except the user's own servers listed below. Returns
        {status, ok, final_url, extract_mode, title, text, truncated, next_start_index} or
        {error, detail, recovery}.
    """.trimIndent().replace("\n", " ") + webFetchServersDescription(egress) + webFetchKeysDescription(keys),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("url", buildJsonObject {
                    put("type", "string")
                    put("description", "The http:// or https:// URL to fetch")
                })
                put("extract_mode", buildJsonObject {
                    put("type", "string")
                    put("description", "raw (default), article (main prose, use to read a page), text, links, or metadata")
                })
                put("max_chars", buildJsonObject {
                    put("type", "integer")
                    put("description", "Maximum characters of text to return")
                })
                put("start_index", buildJsonObject {
                    put("type", "integer")
                    put("description", "Resume offset; pass next_start_index from a truncated result")
                })
                put("include_headers", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Include HTTP response headers (default false; true for HEAD)")
                })
                put("method", buildJsonObject {
                    put("type", "string")
                    put("description", "GET (default), HEAD, POST, PUT, PATCH or DELETE")
                })
                put("headers", buildJsonObject {
                    put("type", "object")
                    put("description", "Optional request headers as a name->value object")
                })
                put("body", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional request body string (POST, PUT, PATCH, DELETE)")
                })
            },
            required = listOf("url"),
        )
    },
    execute = { input ->
        val obj = input.jsonObject
        val url = obj["url"]?.jsonPrimitive?.contentOrNull?.trim()
        if (url.isNullOrBlank()) {
            return@Tool fmTextPart(fmErrEnvelope("missing_url", "url is required"))
        }
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) {
            return@Tool fmTextPart(
                buildJsonObject {
                    put("error", "bad_url")
                    put("detail", "url must start with http:// or https://")
                    put("recovery", "Pass an absolute http(s) URL.")
                }.toString()
            )
        }
        // His listed servers, for this call's chain: every hop must be listed, and so must the first.
        val firstHost = url.toHttpUrlOrNull()?.host
        // No host to start the chain at: public only (an unbound policy would judge each hop alone).
        val policy = firstHost?.let { egress.startingAt(it) } ?: EgressPolicy.PUBLIC_ONLY
        // OkHttp routes a literal-IP host straight to the socket without consulting the
        // GuardedDns wrapper, so refuse a private/loopback/link-local literal deterministically
        // here; the interceptor in withEgressGuard still covers literal redirect hops.
        firstHost?.let { host ->
            if (hostIsBlockedLiteral(host, policy)) {
                return@Tool fmTextPart(
                    buildJsonObject {
                        put("error", "blocked_address")
                        put("detail", "blocked_private_address: $host")
                        put("recovery", BLOCKED_RECOVERY)
                    }.toString()
                )
            }
        }
        val method = webFetchMethod(obj)
        if (method !in WEB_FETCH_METHODS) {
            return@Tool fmTextPart(
                buildJsonObject {
                    put("error", "bad_method")
                    put("detail", "method must be one of ${WEB_FETCH_METHODS.joinToString()}, got $method")
                    put("recovery", "Use GET, HEAD, POST, PUT, PATCH or DELETE.")
                }.toString()
            )
        }
        val bodyStr = obj["body"]?.jsonPrimitive?.contentOrNull
        val writes = method !in WEB_FETCH_READ_METHODS
        if (!allowWrite && writes) {
            return@Tool fmTextPart(
                buildJsonObject {
                    put("error", "write_blocked_unattended")
                    put(
                        "detail",
                        "$method is disabled in unattended runs: a run with no live approval " +
                            "channel must not send model-authored requests that change something " +
                            "on a server.",
                    )
                    put(
                        "recovery",
                        "Use GET or HEAD to read, or ask the user to run $method from the app or " +
                            "their Telegram chat.",
                    )
                }.toString()
            )
        }

        val modeRaw = obj["extract_mode"]?.jsonPrimitive?.contentOrNull
        val mode = parseExtractModeOrNull(modeRaw)
            ?: return@Tool fmTextPart(
                fmErrEnvelope(
                    "bad_extract_mode",
                    "extract_mode must be one of raw, article, text, links, metadata",
                ),
            )
        // A HEAD answer is its status and headers, so it shows them unless told not to.
        val includeHeaders = obj["include_headers"]?.jsonPrimitive?.contentOrNull?.toBoolean() ?: (method == "HEAD")
        val startIndex = obj["start_index"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0
        val defaultCap = if (mode == FetchExtract.RAW) WEB_FETCH_BODY_CAP else WEB_FETCH_EXTRACT_CAP
        val maxCharsAsked = obj["max_chars"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
        val maxChars = maxCharsAsked?.coerceIn(1, defaultCap) ?: defaultCap

        // T6 - a YouTube video read as text comes from its captions (no keys, no headers: a plain read).
        // A call that names a key goes through the key fill below instead, so a key it may not use is
        // refused before anything is sent.
        if (method == "GET" && (mode == FetchExtract.ARTICLE || mode == FetchExtract.TEXT) && obj["headers"] == null &&
            webFetchKeyNames(obj).isEmpty()
        ) {
            YoutubeCaptions.videoId(url)?.let { videoId ->
                return@Tool fmTextPart(
                    YoutubeCaptions.readForTool(egressGuard(client, policy), url, videoId, userAgent, startIndex, maxChars, WEB_FETCH_TIMEOUT_MS),
                )
            }
        }

        fun badRequest(e: IllegalArgumentException) = buildJsonObject {
            put("error", "bad_request")
            put("detail", e.message ?: "Could not build request")
            put("recovery", "Check the URL and header names for invalid characters.")
        }.toString()
        val modelHeaders = try {
            (obj["headers"] as? kotlinx.serialization.json.JsonObject)?.mapNotNull { (name, value) ->
                value.jsonPrimitive.contentOrNull?.let { name to it }
            }.orEmpty()
        } catch (e: IllegalArgumentException) {
            return@Tool fmTextPart(badRequest(e))
        }
        // {{key:NAME}} is filled here, after approval: the stored call keeps the placeholder.
        // In an unattended run only the pinned call fills keys; any other sees none (unknown_key).
        val keyFill = fillWebFetchKeys(url, modelHeaders, bodyStr, keys?.takeIf { keyedCallAllowed(input) }, cleartextAllowed = policy::isMyServer)
        if (keyFill is KeyFill.Refused) return@Tool fmTextPart(keyFill.envelope)
        val keyed = keyFill as? KeyFill.Filled
        val secrets = keyed?.secrets
        fun mask(text: String): String = secrets?.mask(text) ?: text
        // A body cut at the byte cap can end in the first part of a value, which no form matches:
        // after masking, drop the last (longest form - 1) characters, where such a part can sit.
        fun maskBody(text: String, cut: Boolean): String {
            val masked = mask(text)
            return if (cut && secrets != null) masked.dropLast(secrets.longestForm - 1) else masked
        }

        val request = try {
            val builder = Request.Builder().url(keyed?.url ?: url)
            var hasUserAgent = false
            (keyed?.headers ?: modelHeaders).forEach { (name, value) ->
                if (name.equals("User-Agent", ignoreCase = true)) hasUserAgent = true
                builder.header(name, value)
            }
            // Free-reading round - a browser-shaped UA unless the model (or the user's
            // network setting, via [userAgent]) provided one; the transport default is
            // rejected by many sites.
            if (!hasUserAgent) builder.header("User-Agent", userAgent)
            when (method) {
                "GET" -> builder.get()
                "HEAD" -> builder.head()
                // DELETE may go without a body; POST, PUT and PATCH always carry one (empty if none).
                "DELETE" -> builder.method(method, bodyStr?.toRequestBody())
                else -> builder.method(method, (bodyStr ?: "").toRequestBody())
            }
            // The request log masks exactly these values.
            secrets?.let { builder.tag(FilledSecrets::class.java, it) }
            builder.build()
        } catch (e: IllegalArgumentException) {
            return@Tool fmTextPart(mask(badRequest(e)))
        }

        // Guarded client: refuses private / loopback / link-local targets on every hop,
        // whether named by hostname or IP literal, except his listed servers where [policy]
        // allows them. A keyed call also checks every hop's host against each filled key's hosts.
        val guarded = egressGuard(client, policy).let { guardedClient ->
            if (keyed == null) {
                guardedClient
            } else {
                guardedClient.newBuilder()
                    // A keyed plain-http call dials his listed server's private answers only (a NAS
                    // with a global IPv6 address too gets the key, not a refusal).
                    .apply { if (keyed.url.toHttpUrlOrNull()?.isHttps == false) dns(keyedCleartextDns(guardedClient.dns, policy)) }
                    .addNetworkInterceptor(KeyRedirectGuard(keyed.keys, policy::isMyServer))
                    .build()
            }
        }

        val result = withTimeoutOrNull(WEB_FETCH_TIMEOUT_MS) {
            try {
                guarded.newCall(request).execute().use { resp ->
                    val contentType = resp.header("Content-Type")
                    val stream = resp.body.byteStream()
                    // Sniff a small prefix so PDFs (which need a much larger byte budget than
                    // HTML) are detected before a cap is committed to; the prefix is prepended
                    // back by readBoundedWithHead, so no bytes are lost either way.
                    val head = PageReader.sniff(stream)
                    val isPdf = PageReader.isPdf(contentType, head)
                    // A JSON answer is all data, unlike markup: read raw it comes back up to 32 KB
                    // of characters, by default or with a max_chars up to that (maxChars was
                    // clamped to 8 KB before the Content-Type was known, here).
                    val rawChars = if (mode == FetchExtract.RAW && isJsonContentType(contentType)) {
                        maxCharsAsked?.coerceIn(1, WEB_FETCH_EXTRACT_CAP) ?: WEB_FETCH_EXTRACT_CAP
                    } else {
                        maxChars
                    }
                    val byteCap = when {
                        isPdf -> PageReader.PDF_BYTE_CAP
                        mode == FetchExtract.RAW -> rawReadByteCap(startIndex, rawChars)
                        else -> WEB_FETCH_EXTRACT_CAP * 8
                    }
                    val (raw, bodyTruncated) = PageReader.readBoundedWithHead(stream, head, byteCap)
                    // A filled key is masked before any windowing, so a page cut can never
                    // leave part of a value behind.
                    val finalUrl = mask(resp.request.url.toString())
                    val headerMap = if (includeHeaders) {
                        resp.headers.associate { (n, v) -> mask(n) to mask(v) }
                    } else {
                        null
                    }

                    when {
                        isPdf -> {
                            val text = PageReader.pdfText(tempDir, raw, pdfParser)?.let { maskBody(it, bodyTruncated) }
                            if (text == null) {
                                // A PDF that hit the byte cap failed because
                                // of SIZE, not because it is scanned: the old message sent the
                                // user hunting a text layer that was never read.
                                if (bodyTruncated) {
                                    buildPdfCappedEnvelope(resp.code, finalUrl)
                                } else {
                                    buildPdfEmptyEnvelope(resp.code, finalUrl)
                                }
                            } else {
                                buildPdfEnvelope(
                                    status = resp.code,
                                    ok = resp.isSuccessful,
                                    finalUrl = finalUrl,
                                    mode = mode,
                                    text = text,
                                    maxChars = maxChars,
                                    startIndex = startIndex,
                                    bodyTruncated = bodyTruncated,
                                    headers = headerMap,
                                )
                            }
                        }
                        mode == FetchExtract.RAW -> buildRawEnvelope(
                            status = resp.code,
                            ok = resp.isSuccessful,
                            finalUrl = finalUrl,
                            body = maskBody(decodeBody(raw, raw.size, contentType), bodyTruncated),
                            maxChars = rawChars,
                            startIndex = startIndex,
                            bodyTruncated = bodyTruncated,
                            headers = headerMap,
                        )
                        else -> buildExtractEnvelope(
                            status = resp.code,
                            ok = resp.isSuccessful,
                            finalUrl = finalUrl,
                            html = maskBody(decodeBody(raw, raw.size, contentType), bodyTruncated),
                            contentType = contentType,
                            mode = mode,
                            maxChars = maxChars,
                            startIndex = startIndex,
                            bodyTruncated = bodyTruncated,
                            headers = headerMap,
                        )
                    }
                }
            } catch (e: java.io.InterruptedIOException) {
                // OkHttp's callTimeout (set in withEgressGuard) fires this when a call, including
                // a trickling read, runs past the advertised 30s limit; withTimeoutOrNull cannot
                // catch this itself since the blocking execute() call has no suspension point.
                buildJsonObject {
                    put("error", "timeout")
                    put("detail", "Request exceeded the 30s limit.")
                    put("recovery", "The host is slow or unreachable; try a smaller request or a different URL.")
                }.toString()
            } catch (e: java.net.ProtocolException) {
                keyRedirectRefusedEnvelope(e.message.orEmpty()) ?: buildJsonObject {
                    put("error", "network_error")
                    put("detail", e.message ?: e::class.java.simpleName)
                    put("recovery", "Check connectivity and that the host is reachable, then retry.")
                }.toString()
            } catch (e: IOException) {
                val blocked = e.message?.contains("blocked_private_address") == true
                buildJsonObject {
                    put("error", if (blocked) "blocked_address" else "network_error")
                    put("detail", e.message ?: e::class.java.simpleName)
                    put(
                        "recovery",
                        if (blocked) {
                            BLOCKED_RECOVERY
                        } else {
                            "Check connectivity and that the host is reachable, then retry."
                        },
                    )
                }.toString()
            }
        } ?: buildJsonObject {
            put("error", "timeout")
            put("detail", "Request exceeded the 30s limit.")
            put("recovery", "The host is slow or unreachable; try a smaller request or a different URL.")
        }.toString()

        // Last pass over every string in the envelope (error details included).
        fmTextPart(secrets?.let { maskEnvelope(result, it) } ?: result)
    },
)
