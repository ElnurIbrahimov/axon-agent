package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.rikkahub.data.ai.net.ReaderAgent
import me.rerere.rikkahub.data.ai.net.PageReader
import me.rerere.rikkahub.data.ai.net.hostIsBlockedLiteral
import me.rerere.rikkahub.data.ai.net.withEgressGuard
import me.rerere.document.PdfParser
import me.rerere.search.net.decodeBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException

private const val WEB_EXTRACT_TIMEOUT_MS = 30_000L

/**
 * Read a web page as text. A thin wrapper over the same extraction path as
 * `web_fetch(extract_mode=...)`; it exists as its own tool because a model looking to
 * *read* a page reaches for a reading verb, not for a transport primitive.
 */
fun webExtractTool(
    client: OkHttpClient,
    tempDir: File? = null,
    pdfParser: (File) -> String? = { PdfParser.parserPdf(it) },
    userAgent: String = ReaderAgent.DEFAULT,
    /** Free-reading round - render seam for pages a plain GET cannot read (null = unavailable). */
    renderFallback: (suspend (String) -> String?)? = null,
): Tool = Tool(
    name = "web_extract",
    description = """
        Read a web page and return its readable content with navigation, ads and boilerplate
        removed. mode: 'article' (default, main prose), 'text' (all body text), 'links',
        or 'metadata'. max_chars caps the result (default 32768); when truncated=true pass
        next_start_index back as start_index to continue reading. PDF links are detected and
        parsed to text (document:"pdf" marks it), so this also works for PDF URLs. A YouTube video
        link returns the video's captions as a transcript with a timestamp every 30 s (youtube
        marks it; "This video has no captions" when it has none). Use this
        instead of web_fetch when you want to read a page rather than inspect its markup.
        Pages that build their content with JavaScript may return empty_extraction; retry
        with render:true (renders the page on-device first), or use the browser tools for
        those. Returns {status, final_url, title, text, truncated,
        next_start_index} or {error, detail, recovery}.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("url", buildJsonObject {
                    put("type", "string")
                    put("description", "The http:// or https:// URL to read")
                })
                put("mode", buildJsonObject {
                    put("type", "string")
                    put("description", "article (default), text, links, or metadata")
                })
                put("max_chars", buildJsonObject {
                    put("type", "integer")
                    put("description", "Maximum characters of text to return")
                })
                put("start_index", buildJsonObject {
                    put("type", "integer")
                    put("description", "Resume offset; pass next_start_index from a truncated result")
                })
                put("render", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Render the page in an on-device browser first (for JavaScript-heavy pages). Slower; use after an empty_extraction result.")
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
                fmErrEnvelope("bad_url", "url must start with http:// or https://"),
            )
        }
        // OkHttp routes a literal-IP host straight to the socket without consulting the
        // GuardedDns wrapper, so refuse a private/loopback/link-local literal deterministically
        // here; withEgressGuard's interceptor still covers literal redirect hops.
        url.toHttpUrlOrNull()?.host?.let { host ->
            if (hostIsBlockedLiteral(host)) {
                return@Tool fmTextPart(
                    buildJsonObject {
                        put("error", "blocked_address")
                        put("detail", "blocked_private_address: $host")
                        put(
                            "recovery",
                            "This tool refuses private, loopback and link-local addresses.",
                        )
                    }.toString()
                )
            }
        }

        val mode = parseExtractModeOrNull(obj["mode"]?.jsonPrimitive?.contentOrNull ?: "article")
            ?: return@Tool fmTextPart(
                fmErrEnvelope("bad_mode", "mode must be one of article, text, links, metadata"),
            )
        if (mode == FetchExtract.RAW) {
            return@Tool fmTextPart(
                fmErrEnvelope(
                    "bad_mode",
                    "web_extract does not serve raw markup; use web_fetch with extract_mode='raw'",
                ),
            )
        }

        val startIndex = obj["start_index"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0
        val maxChars = obj["max_chars"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
            ?.coerceIn(1, WEB_FETCH_EXTRACT_CAP) ?: WEB_FETCH_EXTRACT_CAP

        // T6 - a YouTube video is read from its captions: the page itself holds no transcript.
        if (mode == FetchExtract.ARTICLE || mode == FetchExtract.TEXT) {
            YoutubeCaptions.videoId(url)?.let { videoId ->
                return@Tool fmTextPart(
                    YoutubeCaptions.readForTool(client.withEgressGuard(), url, videoId, userAgent, startIndex, maxChars, WEB_EXTRACT_TIMEOUT_MS),
                )
            }
        }

        // Free-reading round - the render rung: JavaScript-heavy pages a plain GET cannot
        // read are rendered on-device (headless WebView + Readability) via the seam.
        val render = obj["render"]?.jsonPrimitive?.contentOrNull?.toBoolean() ?: false
        if (render) {
            val seam = renderFallback ?: return@Tool fmTextPart(
                fmErrEnvelope(
                    "render_unavailable",
                    "Rendering needs a live conversation browser session; retry without render, " +
                        "or use browser_open + browser_get_text.",
                ),
            )
            val rendered = withTimeoutOrNull(WEB_EXTRACT_TIMEOUT_MS) { seam(url) }
            if (rendered.isNullOrBlank()) {
                return@Tool fmTextPart(
                    fmErrEnvelope(
                        "render_failed",
                        "Rendering produced no text (load failure, empty page, or the browser " +
                            "session was busy); fall back to the browser tools.",
                    ),
                )
            }
            // The render branch ignored start_index and reported no
            // continuation: a 200k-char rendered page was clipped at the cap with no way to
            // read past it. Mirror the plain-GET window semantics.
            val window = rendered.drop(startIndex).take(maxChars)
            val more = startIndex + window.length < rendered.length
            return@Tool fmTextPart(
                buildJsonObject {
                    put("status", 200)
                    put("final_url", url)
                    put("render", true)
                    put("text", window)
                    put("truncated", more)
                    if (more) put("next_start_index", startIndex + window.length)
                }.toString(),
            )
        }

        val guarded = client.withEgressGuard()

        val result = withTimeoutOrNull(WEB_EXTRACT_TIMEOUT_MS) {
            try {
                // Free-reading round - browser-shaped UA for page reads (see ReaderAgent).
                guarded.newCall(Request.Builder().url(url).header("User-Agent", userAgent).get().build()).execute().use { resp ->
                    val contentType = resp.header("Content-Type")
                    val stream = resp.body.byteStream()
                    // Sniff before capping: PDFs need a much larger byte budget than HTML
                    // (see PageReader.PDF_BYTE_CAP); the prefix is re-prepended so nothing
                    // is lost on either branch.
                    val head = PageReader.sniff(stream)
                    val isPdf = PageReader.isPdf(contentType, head)
                    if (isPdf) {
                        val (raw, bodyTruncated) =
                            PageReader.readBoundedWithHead(stream, head, PageReader.PDF_BYTE_CAP)
                        val text = PageReader.pdfText(tempDir, raw, pdfParser)
                        if (text == null) {
                            // Parity with WebFetchTool: a PDF
                            // that hit the byte cap failed because of SIZE, not because it
                            // is scanned; the "no text layer" label sent users hunting a
                            // text layer that was never read.
                            if (bodyTruncated) {
                                buildPdfCappedEnvelope(resp.code, resp.request.url.toString())
                            } else {
                                buildPdfEmptyEnvelope(resp.code, resp.request.url.toString())
                            }
                        } else {
                            buildPdfEnvelope(
                                status = resp.code,
                                ok = resp.isSuccessful,
                                finalUrl = resp.request.url.toString(),
                                mode = mode,
                                text = text,
                                maxChars = maxChars,
                                startIndex = startIndex,
                                bodyTruncated = bodyTruncated,
                                headers = null,
                            )
                        }
                    } else {
                        val (raw, bodyTruncated) =
                            PageReader.readBoundedWithHead(stream, head, WEB_FETCH_EXTRACT_CAP * 8)
                        buildExtractEnvelope(
                            status = resp.code,
                            ok = resp.isSuccessful,
                            finalUrl = resp.request.url.toString(),
                            html = decodeBody(raw, raw.size, contentType),
                            contentType = contentType,
                            mode = mode,
                            maxChars = maxChars,
                            startIndex = startIndex,
                            bodyTruncated = bodyTruncated,
                            headers = null,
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
                    put("recovery", "The host is slow or unreachable; try a different URL.")
                }.toString()
            } catch (e: IOException) {
                val blocked = e.message?.contains("blocked_private_address") == true
                buildJsonObject {
                    put("error", if (blocked) "blocked_address" else "network_error")
                    put("detail", e.message ?: e::class.java.simpleName)
                    put(
                        "recovery",
                        if (blocked) {
                            "This tool refuses private, loopback and link-local addresses."
                        } else {
                            "Check connectivity and that the host is reachable, then retry."
                        },
                    )
                }.toString()
            }
        } ?: buildJsonObject {
            put("error", "timeout")
            put("detail", "Request exceeded the 30s limit.")
            put("recovery", "The host is slow or unreachable; try a different URL.")
        }.toString()

        fmTextPart(result)
    },
)
