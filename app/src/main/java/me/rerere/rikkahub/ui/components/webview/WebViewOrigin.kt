package me.rerere.rikkahub.ui.components.webview

/**
 * Artifacts v2 - per-document WebView origins.
 *
 * Web storage (localStorage/IndexedDB) is partitioned by (scheme, host, port), so loading
 * every document under the single [WEB_VIEW_BASE_URL] origin made ALL previews and saved
 * micro-apps share one storage bucket: two apps collided on the same keys and could read
 * each other's data. Each document now gets its own subdomain of the virtual host:
 * - saved artifacts key by artifact id, so state survives version updates;
 * - unsaved previews key by content hash, so each document is isolated.
 */
internal fun webViewOriginHost(raw: String): String {
    val label = raw.lowercase().filter { it.isLetterOrDigit() }.take(40)
    return "a" + label.ifBlank { "x" }
}
