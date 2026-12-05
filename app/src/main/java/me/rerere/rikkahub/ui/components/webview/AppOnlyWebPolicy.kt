package me.rerere.rikkahub.ui.components.webview

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.URI
import java.net.URISyntaxException

/**
 * What a WebView that renders model-written content (an ```html preview, its full-screen view, a
 * mermaid diagram) does with a navigation. Such content can come from a run that read his SMS
 * or notifications, so it must never send anything off the phone by itself: a navigation he did
 * not tap (meta refresh, `location =`, a timer) is dropped, a link he taps goes to his browser
 * only after the in-app sheet shows where it goes. Only the document the app loaded is ever the
 * top page: a main-frame navigation to the app's own origin (an asset page, which has neither
 * the CSP nor the guard) is dropped too, tapped or not.
 */
internal enum class AppOnlyNavigation { STAY, OPEN_EXTERNALLY, DROP }

internal fun appOnlyNavigation(url: String, hasGesture: Boolean, isMainFrame: Boolean = true): AppOnlyNavigation {
    val uri = parseUri(url) ?: return AppOnlyNavigation.DROP
    val scheme = uri.scheme?.lowercase()
    return when {
        isAppOrigin(uri) -> if (isMainFrame) AppOnlyNavigation.DROP else AppOnlyNavigation.STAY
        hasGesture && (scheme == "http" || scheme == "https") -> AppOnlyNavigation.OPEN_EXTERNALLY
        else -> AppOnlyNavigation.DROP
    }
}

/**
 * What the confirm sheet shows for a tapped link before it leaves the app: its registrable
 * [domain] first (bold), the full parsed [host], and the first 80 characters of the URL. The host
 * is the URL parser's, never userinfo (`wikipedia.org@evil.example`) or a path that looks like a
 * host. OkHttp's parser accepts a `_` in a name as WebView does; java.net.URI does not.
 */
internal data class ExternalLinkSummary(val domain: String, val host: String, val shown: String)

internal fun externalLinkSummary(url: String): ExternalLinkSummary {
    val parsed = url.trim().toHttpUrlOrNull()
    val host = parsed?.host
        ?: url.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#')
            .substringAfterLast('@').substringBefore(':')
    val domain = try {
        parsed?.topPrivateDomain()
    } catch (e: IllegalStateException) {
        // The bundled public suffix list could not be read: the host alone still says it.
        null
    } ?: host
    return ExternalLinkSummary(domain, host, url.take(80))
}

/** What such a WebView does with a subresource request. */
internal enum class AppOnlyRequest {
    /** The app's own asset (`https://rikkahub.local/assets/…`, also from `<id>.rikkahub.local`). */
    SERVE_ASSET,
    /** `data:` or `blob:`: never reaches the network, so the WebView handles it as usual. */
    PASS_LOCAL,
    /** Anything else (a remote image, a script, a frame): an empty answer, no network. */
    BLOCK,
}

/**
 * An asset page (`.html`/`.htm`) is never served to a model page, as its top page or in a frame:
 * it is a document with neither the CSP nor the guard, and one reads `?data=` into its DOM. Nor
 * is any asset served as the top page ([isMainFrame]).
 */
internal fun appOnlyRequest(url: String, isMainFrame: Boolean = false): AppOnlyRequest {
    val scheme = url.trim().substringBefore(':', missingDelimiterValue = "").lowercase()
    if (scheme == "data" || scheme == "blob") return AppOnlyRequest.PASS_LOCAL
    val uri = parseUri(url) ?: return AppOnlyRequest.BLOCK
    val path = uri.path ?: return AppOnlyRequest.BLOCK
    if (!isAppOrigin(uri) || !path.startsWith("/assets/") || ".." in path) return AppOnlyRequest.BLOCK
    val extension = path.substringAfterLast('/').substringAfterLast('.', "").lowercase()
    return if (isMainFrame || extension == "html" || extension == "htm") AppOnlyRequest.BLOCK else AppOnlyRequest.SERVE_ASSET
}

/** Whether such a WebView may load [url] as a subresource ([appOnlyRequest] is not BLOCK). */
internal fun appOnlyRequestAllowed(url: String): Boolean = appOnlyRequest(url) != AppOnlyRequest.BLOCK

private fun isAppOrigin(uri: URI): Boolean {
    val scheme = uri.scheme?.lowercase()
    if (scheme != "https" && scheme != "http") return false
    val host = uri.host?.lowercase() ?: return false
    return host == APP_HOST || host.endsWith(".$APP_HOST")
}

/** Null for a URL that does not parse: refused (it can't be shown to be the app's own). */
private fun parseUri(url: String): URI? = try {
    URI(url.trim())
} catch (_: URISyntaxException) {
    null
}

private const val APP_HOST = "rikkahub.local"
