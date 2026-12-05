package me.rerere.rikkahub.ui.pages.artifact

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.ui.components.message.tools.artifactPreviewHtml
import me.rerere.rikkahub.ui.components.webview.WebViewContentCache
import me.rerere.rikkahub.ui.components.webview.webViewOriginHost
import me.rerere.rikkahub.ui.context.Navigator

/**
 * Artifacts round - the shared viewer opener: wrap the document, store it in the content
 * cache off the main thread, then navigate to the per-artifact WebView origin. Used by the
 * gallery, the version-history dialog and the unified search artifacts arm.
 */
internal suspend fun openArtifactViewer(
    context: Context,
    navigator: Navigator,
    artifactId: String,
    kind: String,
    content: String,
) {
    val html = artifactPreviewHtml(kind, content)
    val contentId = withContext(Dispatchers.IO) {
        WebViewContentCache.store(context.cacheDir, html)
    }
    navigator.navigate(
        Screen.WebView(
            contentId = contentId,
            storageHost = webViewOriginHost(artifactId),
            artifactId = artifactId,
        )
    )
}
