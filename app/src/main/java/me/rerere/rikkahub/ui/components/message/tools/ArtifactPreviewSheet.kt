package me.rerere.rikkahub.ui.components.message.tools

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.repository.ArtifactRepository
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.ui.components.richtext.HighlightCodeBlock
import me.rerere.rikkahub.ui.components.webview.WebViewContentCache
import me.rerere.rikkahub.ui.components.webview.webViewOriginHost
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.pages.artifact.shareArtifact
import org.koin.compose.koinInject
import me.rerere.rikkahub.ui.components.ui.AppSecondaryButton
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton

/**
 * SOTA round - renderable artifacts from JS execution: when a tool result carries an
 * HTML/SVG document, the chat step can open it in the app's sandboxed WebView preview
 * (same infra as markdown preview) or copy it out.
 */

internal const val ARTIFACT_KIND_HTML = "html"
internal const val ARTIFACT_KIND_SVG = "svg"

/** Preview budget: larger documents are copy-only (the WebView load would be a stall). */
internal const val ARTIFACT_MAX_PREVIEW_CHARS = 512 * 1024

/** A detected renderable artifact (kind + full document body). */
internal data class DetectedArtifact(val kind: String, val content: String)

/**
 * Detect a renderable document at the head of a tool result. Conservative by design: only
 * the first 400 trimmed characters are inspected, so prose that merely mentions "<html>"
 * deep in the body is not mistaken for an artifact.
 */
internal fun detectArtifactKind(text: String): String? {
    val head = text.trimStart().take(400).lowercase()
    if (head.isEmpty()) return null
    return when {
        head.startsWith("<!doctype html") || head.startsWith("<html") -> ARTIFACT_KIND_HTML
        head.startsWith("<svg") || "<svg" in head -> ARTIFACT_KIND_SVG
        "<html" in head || "<body" in head -> ARTIFACT_KIND_HTML
        else -> null
    }
}

/**
 * The artifact carried by a tool result, if any. eval_javascript returns a JSON payload
 * `{logs, result}`; the artifact is checked on `result`.
 */
internal fun artifactOf(context: ToolUIContext): DetectedArtifact? {
    val result = context.content.getStringContent("result") ?: return null
    val kind = detectArtifactKind(result) ?: return null
    return DetectedArtifact(kind = kind, content = result)
}

/** Wrap the document for the sandboxed preview (SVG gets a neutral, centered page). */
internal fun artifactPreviewHtml(kind: String, content: String): String =
    if (kind == ARTIFACT_KIND_SVG) {
        "<!doctype html><html><body style=\"margin:0;display:grid;place-items:center;background:#111\">$content</body></html>"
    } else {
        content
    }

@Composable
internal fun ArtifactPreviewSheet(
    artifact: DetectedArtifact,
    onDismissRequest: () -> Unit,
    source: String? = null,
) {
    val navController = LocalNavController.current
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val tooLarge = artifact.content.length > ARTIFACT_MAX_PREVIEW_CHARS
    val repository = koinInject<ArtifactRepository>()
    // A @Composable read, hoisted out of the save coroutine.
    val conversationId = me.rerere.rikkahub.ui.context.LocalConversationId.current
    val scope = rememberCoroutineScope()
    var saved by remember { mutableStateOf(false) }

    // Already-saved documents open with the button latched (hash-deduped).
    LaunchedEffect(artifact.content) {
        saved = repository.findByContent(artifact.content) != null
    }

    Column(
        modifier = Modifier
            .fillMaxHeight(0.8f)
            .padding(16.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = stringResource(R.string.artifact_preview_title, artifact.kind.uppercase()),
            style = MaterialTheme.typography.headlineSmall,
        )
        Text(
            text = stringResource(R.string.artifact_preview_size, artifact.content.length),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (!source.isNullOrBlank()) {
            Text(
                text = stringResource(R.string.artifact_source, source),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        // FlowRow, not Row: at 360dp the four/five action
        // buttons (Save / Open gallery / Open preview / Copy / Share) overflowed a plain Row
        // and the trailing ones sat off-screen where they could not be tapped at all.
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            AppPrimaryButton(
                onClick = {
                    scope.launch {
                        repository.save(
                            kind = artifact.kind,
                            content = artifact.content,
                            source = source ?: "chat",
                            // The preview opens inside a chat, so the save
                            // belongs to it.
                            conversationId = conversationId,
                        )
                        saved = true
                    }
                },
                enabled = !saved,
            ) {
                Text(
                    stringResource(
                        if (saved) R.string.artifact_saved else R.string.artifact_save
                    )
                )
            }
            if (saved) {
                AppSecondaryButton(
                    onClick = {
                        onDismissRequest()
                        navController.navigate(Screen.Artifacts)
                    },
                ) {
                    Text(stringResource(R.string.artifact_open_gallery))
                }
            }
            AppPrimaryButton(
                onClick = {
                    if (!tooLarge) {
                        // Perf - html build + hashing + file IO stay off the main thread.
                        scope.launch {
                            val html = artifactPreviewHtml(artifact.kind, artifact.content)
                            val contentId = withContext(Dispatchers.IO) {
                                WebViewContentCache.store(context.cacheDir, html)
                            }
                            onDismissRequest()
                            navController.navigate(
                                Screen.WebView(
                                    contentId = contentId,
                                    storageHost = webViewOriginHost(contentId),
                                )
                            )
                        }
                    }
                },
                enabled = !tooLarge,
            ) {
                Text(stringResource(R.string.artifact_open_preview))
            }
            AppSecondaryButton(
                onClick = { clipboard.setText(AnnotatedString(artifact.content)) },
            ) {
                Text(stringResource(R.string.artifact_copy))
            }
            AppSecondaryButton(
                onClick = {
                    scope.launch {
                        shareArtifact(context, "artifact", artifact.kind, artifact.content)
                    }
                },
            ) {
                Text(stringResource(R.string.artifact_share))
            }
        }
        if (tooLarge) {
            Text(
                text = stringResource(R.string.artifact_too_large),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        HighlightCodeBlock(
            code = artifact.content.take(1500),
            language = if (artifact.kind == ARTIFACT_KIND_SVG) "xml" else "html",
        )
    }
}
