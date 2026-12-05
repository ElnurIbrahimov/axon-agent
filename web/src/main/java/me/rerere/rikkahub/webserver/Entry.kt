package me.rerere.rikkahub.webserver

import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.http.content.staticResources
import io.ktor.server.plugins.compression.Compression
import io.ktor.server.plugins.defaultheaders.DefaultHeaders
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE

fun startWebServer(
    port: Int = 8080,
    host: String = "0.0.0.0",
    module: suspend Application.() -> Unit
): EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration> {
    return embeddedServer(CIO, port = port, host = host, module = {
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
        install(DefaultHeaders) {
            // The SPA can render model / scraped content, so the origin
            // gets a content policy as a second line of defence behind the markdown
            // sanitizer. React Router's SPA bootstrap ships small inline scripts and the
            // workbench previews import mermaid from esm.sh inside a sandboxed srcdoc
            // iframe (srcdoc inherits this policy), so script-src must allow inline and
            // esm.sh; everything else stays locked to this origin. Framing, plugins,
            // <base> hijack and cross-origin form posts are closed outright.
            //
            // The mermaid ESM import is pinned to an
            // exact version on the web-ui side (mermaid@11.4.1) so the CDN can no longer
            // serve a different minor automatically; a full self-host/vendoring of mermaid
            // (removing the esm.sh exception entirely) is deferred - see
            // docs/references/distribution-and-permissions.md.
            header(
                "Content-Security-Policy",
                "default-src 'self'; " +
                    "script-src 'self' 'unsafe-inline' https://esm.sh; " +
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
            )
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
