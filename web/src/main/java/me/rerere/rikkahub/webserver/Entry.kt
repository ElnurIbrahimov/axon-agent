package me.rerere.rikkahub.webserver

import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.http.content.staticResources
import io.ktor.server.plugins.compression.Compression
import io.ktor.server.plugins.defaultheaders.DefaultHeaders
import io.ktor.server.request.path
import io.ktor.server.response.header
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE
import java.security.MessageDigest
import java.util.Base64

private const val CONTENT_SECURITY_POLICY = "Content-Security-Policy"

/**
 * The page the workbench shows AI-written HTML, SVG and Mermaid in (web-ui/public/preview.html).
 * It is the one path served with [PREVIEW_CONTENT_SECURITY_POLICY] instead of the app's policy.
 */
internal const val PREVIEW_PAGE_PATH = "/preview.html"

/**
 * The preview page's policy. Pages the AI writes may run inline scripts and load libraries from
 * esm.sh, so this is looser than the app's own policy, and that is only safe because of the
 * `sandbox` directive: without allow-same-origin the page gets an opaque origin, so it cannot
 * read the web UI's localStorage (the sign-in token) or its cookies. It may make no requests of
 * its own (connect-src falls back to default-src 'none') and loads nothing else from this server
 * except scripts, which it needs for the bundled Mermaid at /vendor/mermaid.min.js.
 * Only the web UI itself may frame it.
 */
internal const val PREVIEW_CONTENT_SECURITY_POLICY =
    "sandbox allow-scripts; " +
        "default-src 'none'; " +
        "script-src 'self' 'unsafe-inline' https://esm.sh; " +
        "style-src 'unsafe-inline'; " +
        "img-src data: blob:; " +
        "font-src data:; " +
        "media-src blob: https:; " +
        "frame-src blob: data:; " +
        "worker-src blob:; " +
        "frame-ancestors 'self'; " +
        "object-src 'none'; " +
        "base-uri 'none'; " +
        "form-action 'none'"

fun startWebServer(
    port: Int = 8080,
    host: String = "0.0.0.0",
    module: suspend Application.() -> Unit
): EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration> {
    return embeddedServer(CIO, port = port, host = host, module = {
        // The SPA shell is fixed when the APK is built; its inline start-up scripts are allowed
        // by hash, read once from the same static/index.html the route below serves.
        val shellScriptHashes = environment.classLoader
            .getResourceAsStream("static/index.html")
            ?.use { it.readBytes().toString(Charsets.UTF_8) }
            ?.let(::inlineScriptHashes)
            .orEmpty()
        install(Compression)
        // No CORS grants are configured on purpose. The SPA is served by this same server
        // (same-origin requests need no grant), and the vite dev server proxies /api
        // server-side (web-ui/vite.config.ts), so no browser workflow needs one either.
        // The previous anyHost()/anyMethod() let any website reach this API from a browser.
        install(SSE)
        // The dependency was declared in web/build.gradle.kts but
        // never installed, so ETag/Last-Modified revalidation for cached assets (the SPA
        // shell, versioned bundles) never happened - a supply-chain/availability nicety with
        // no functional test to notice. Install it instead of keeping a dead dependency.
        install(io.ktor.server.plugins.conditionalheaders.ConditionalHeaders)
        // The preview page gets its own sandboxed policy. DefaultHeaders below leaves a header
        // that is already on the response alone, so this is the only policy that page carries.
        intercept(ApplicationCallPipeline.Plugins) {
            if (call.request.path() == PREVIEW_PAGE_PATH) {
                call.response.header(CONTENT_SECURITY_POLICY, PREVIEW_CONTENT_SECURITY_POLICY)
            }
        }
        install(DefaultHeaders) {
            // The SPA renders model and scraped content, so the origin gets a content policy as
            // a second line of defence behind the markdown sanitizer. Scripts come only from
            // this server's own files plus the shell's inline start-up scripts by hash: no
            // 'unsafe-inline' and no CDN, so an injected script cannot run and take the sign-in
            // token. AI-written pages run in the sandboxed preview page instead. Styles keep
            // 'unsafe-inline' (the shell's style attributes, run-time theme and toast styles).
            // Framing, plugins, <base> hijack and cross-origin form posts are closed outright.
            header(CONTENT_SECURITY_POLICY, appContentSecurityPolicy(shellScriptHashes))
            header("X-Content-Type-Options", "nosniff")
            header("Referrer-Policy", "no-referrer")
        }
        routing {
            staticResources("/", "static") {
                default("index.html")
                enableAutoHeadResponse()
                // The singlePageApplication call was dropped: inside this
                // config lambda it resolved against the outer Routing receiver and
                // registered a second static route over classpath "" that can never match.
                // The SPA fallback is this route's own tailcard; unmatched GET /api/**
                // paths are answered by the API module's explicit JSON-404 tailcard.
            }
        }
        module()
    })
}

/** The policy on every response except the preview page's. */
internal fun appContentSecurityPolicy(scriptHashes: List<String>): String =
    "default-src 'self'; " +
        // 'wasm-unsafe-eval' lets the code highlighter compile its WebAssembly; it allows no eval
        // and no inline script.
        "script-src " + (listOf("'self'", "'wasm-unsafe-eval'") + scriptHashes).joinToString(" ") + "; " +
        "style-src 'self' 'unsafe-inline'; " +
        "img-src 'self' data: blob:; " +
        "font-src 'self' data:; " +
        "media-src 'self' blob: https:; " +
        "connect-src 'self'; " +
        "frame-src 'self' blob: data:; " +
        "worker-src 'self' blob:; " +
        "manifest-src 'self'; " +
        "frame-ancestors 'none'; " +
        "object-src 'none'; " +
        "base-uri 'none'; " +
        "form-action 'self'"

private val SCRIPT_ELEMENT = Regex("""<script\b([^>]*)>([\s\S]*?)</script\s*>""", RegexOption.IGNORE_CASE)
private val SRC_ATTRIBUTE = Regex("""\ssrc\s*=""", RegexOption.IGNORE_CASE)

/**
 * CSP source expressions ('sha256-...') for each distinct inline script in [html]. Scripts with a
 * src attribute are left out: 'self' covers them. The browser hashes the script text after HTML
 * parsing, which turns CRLF and a lone CR into LF, so the text is normalised the same way first.
 */
internal fun inlineScriptHashes(html: String): List<String> =
    SCRIPT_ELEMENT.findAll(html)
        .filterNot { SRC_ATTRIBUTE.containsMatchIn(it.groupValues[1]) }
        .map { match ->
            val text = match.groupValues[2].replace("\r\n", "\n").replace('\r', '\n')
            val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            "'sha256-" + Base64.getEncoder().encodeToString(digest) + "'"
        }
        .distinct()
        .toList()
