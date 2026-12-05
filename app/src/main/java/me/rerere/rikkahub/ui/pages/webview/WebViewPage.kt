package me.rerere.rikkahub.ui.pages.webview

import androidx.compose.material3.LoadingIndicator
import androidx.compose.runtime.LaunchedEffect
import me.rerere.hugeicons.HugeIcons
import kotlinx.coroutines.launch
import me.rerere.hugeicons.stroke.MagicWand01
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.Bug01
import me.rerere.hugeicons.stroke.Download01
import me.rerere.hugeicons.stroke.Earth
import me.rerere.hugeicons.stroke.Refresh01
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.stroke.MoreVertical
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.webview.WEB_VIEW_BASE_URL
import me.rerere.rikkahub.ui.components.webview.WebView
import me.rerere.rikkahub.ui.components.webview.WebViewContentCache
import me.rerere.rikkahub.ui.components.webview.rememberWebViewState
import me.rerere.rikkahub.ui.theme.JetbrainsMono
import me.rerere.rikkahub.ui.components.ui.AppBottomSheet
import me.rerere.rikkahub.ui.components.ui.AppDropdownMenu
import me.rerere.rikkahub.ui.components.ui.AppMenuItem
import me.rerere.rikkahub.ui.components.ui.AppPage
import me.rerere.rikkahub.ui.components.ui.AppPageDefaults
import me.rerere.rikkahub.utils.minus

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WebViewPage(url: String, contentId: String, storageHost: String? = null, artifactId: String? = null) {
    val context = LocalContext.current
    // Artifacts v2 - per-document origin: storage is partitioned by host, so each artifact
    // gets its own subdomain (state isolated between apps, stable across version updates).
    val baseUrl = if (storageHost.isNullOrBlank()) WEB_VIEW_BASE_URL else "https://$storageHost.rikkahub.local"
    // Perf - the cached file can be up to ~512KB; keep the read off the main thread and
    // show a loader until it lands. Only pure links (url) skip the loader branch.
    val loadedContent by produceState<String?>(initialValue = null, contentId, url) {
        if (url.isEmpty()) {
            value = withContext(Dispatchers.IO) {
                // Artifact HTML is model-authored and renders with full network
                // reach: a beacon (fetch/img/WebSocket) could exfiltrate with no tool call and
                // no approval. The CSP keeps inline scripts/styles + local/data resources
                // working while blocking every network sink ("Open in browser" stays the
                // deliberate escape hatch).
                WebViewContentCache.load(context.cacheDir, contentId)?.let(::withArtifactCsp)
            }
        }
    }
    val state = if (url.isNotEmpty()) {
        rememberWebViewState(
            url = url,
            settings = {
                builtInZoomControls = true
                displayZoomControls = false
                useWideViewPort = true
                loadWithOverviewMode = true
            })
    } else {
        rememberWebViewState(
            data = loadedContent.orEmpty(),
            baseUrl = baseUrl,
            mimeType = "text/html",
            settings = {
                builtInZoomControls = true
                displayZoomControls = false
                useWideViewPort = true
                loadWithOverviewMode = true
            }
        )
    }

    var showDropdown by remember { mutableStateOf(false) }
    var showConsoleSheet by remember { mutableStateOf(false) }
    val pdfScope = androidx.compose.runtime.rememberCoroutineScope()
    val toaster = me.rerere.rikkahub.ui.context.LocalToaster.current
    val resources = androidx.compose.ui.platform.LocalResources.current
    var editSelection by remember { mutableStateOf<String?>(null) }
    if (artifactId != null) {
        editSelection?.let { selection ->
            me.rerere.rikkahub.ui.pages.artifact.ArtifactEditSheet(
                artifactId = artifactId,
                selection = selection,
                onDismiss = { editSelection = null },
            )
        }
    }
    val sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden)

    BackHandler(state.canGoBack) {
        state.goBack()
    }

    AppPage(
        title = state.pageTitle?.takeIf { it.isNotEmpty() } ?: state.currentUrl ?: "",
        // A WebView never scrolls the bar away.
        compact = true,
        // The gesture steps back through the page's history; the arrow leaves.
        navigationIcon = { me.rerere.rikkahub.ui.components.nav.BackButton(honourGuards = false) },
        actions = {
            if (artifactId != null) {
                val editScope = androidx.compose.runtime.rememberCoroutineScope()
                IconButton(onClick = {
                    // Whatever is selected on the page is what changes; nothing selected means the whole.
                    editScope.launch { editSelection = state.selectedText() }
                }) {
                    Icon(HugeIcons.MagicWand01, contentDescription = stringResource(R.string.artifact_edit_title))
                }
            }
            IconButton(onClick = { state.reload() }) {
                Icon(HugeIcons.Refresh01, contentDescription = stringResource(R.string.accessibility_refresh_page))
            }

            IconButton(
                onClick = { state.goForward() },
                enabled = state.canGoForward
            ) {
                Icon(HugeIcons.ArrowRight01, contentDescription = stringResource(R.string.accessibility_forward))
            }

            val urlHandler = LocalUriHandler.current
            IconButton(
                onClick = { showDropdown = true }
            ) {
                Icon(HugeIcons.MoreVertical, contentDescription = stringResource(R.string.accessibility_more_options))

                AppDropdownMenu(
                    expanded = showDropdown,
                    onDismissRequest = { showDropdown = false }
                ) {
                    AppMenuItem(
                        text = { Text(stringResource(R.string.webview_open_in_browser)) },
                        leadingIcon = { Icon(HugeIcons.Earth, contentDescription = null) },
                        // Disabled when there is no URL to open; the
                        // entry used to sit there as a dead tap (local renders).
                        enabled = state.currentUrl?.isNotBlank() == true,
                        onClick = {
                            showDropdown = false
                            state.currentUrl?.let { url ->
                                if (url.isNotBlank()) {
                                    urlHandler.openUri(url)
                                }
                            }
                        }
                    )
                    // A reply preview or an artifact (the app's own page, not a website) prints to
                    // a PDF in Documents/Axon with no dialog, in its print theme.
                    if (url.isEmpty()) {
                        AppMenuItem(
                            text = { Text(stringResource(R.string.save_as_pdf)) },
                            leadingIcon = { Icon(HugeIcons.Download01, contentDescription = null) },
                            enabled = loadedContent != null && !state.isLoading,
                            onClick = {
                                showDropdown = false
                                val view = state.webView ?: return@AppMenuItem
                                pdfScope.launch { saveWebViewAsPdf(context, view, state.pageTitle, toaster, resources) }
                            },
                        )
                    }
                    AppMenuItem(
                        text = { Text(stringResource(R.string.webview_console_logs)) },
                        leadingIcon = { Icon(HugeIcons.Bug01, contentDescription = null) },
                        onClick = {
                            showDropdown = false
                            showConsoleSheet = true
                        }
                    )
                }
            }
        },
    ) { padding ->
        // Full-bleed: the page takes the bars and the system insets, not the page margin.
        val bleed = padding - PaddingValues(horizontal = AppPageDefaults.HorizontalPadding)
        if (url.isEmpty() && loadedContent == null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(bleed),
                contentAlignment = Alignment.Center,
            ) {
                LoadingIndicator()
            }
        } else {
            // U3 - an artifact opened full screen refreshes its gallery picture.
            var pageView by remember { mutableStateOf<android.webkit.WebView?>(null) }
            WebView(
                state = state,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(bleed),
                onCreated = { pageView = it },
                // A model-written page stays in the app (a tapped link goes to his browser only
                // after the in-app sheet shows where); a plain link (url) browses as before.
                appOnly = url.isEmpty(),
            )
            if (artifactId != null) {
                LaunchedEffect(state.isLoading, pageView) {
                    val view = pageView ?: return@LaunchedEffect
                    if (state.isLoading) return@LaunchedEffect
                    kotlinx.coroutines.delay(me.rerere.rikkahub.ui.pages.artifact.ArtifactThumbs.SETTLE_MS)
                    me.rerere.rikkahub.ui.pages.artifact.ArtifactThumbs.capture(context, artifactId, view)
                }
            }
        }
    }

    if (showConsoleSheet) {
        AppBottomSheet(
            onDismissRequest = { showConsoleSheet = false },
            sheetState = sheetState
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp)
            ) {
                Text(
                    text = stringResource(R.string.webview_console_logs),
                    style = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier.padding(bottom = 16.dp)
                )

                SelectionContainer {
                    LazyColumn {
                        items(state.consoleMessages) { message ->
                            Text(
                                text = "${message.messageLevel().name}: ${message.message()}\n" +
                                    "Source: ${message.sourceId()}:${message.lineNumber()}",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = JetbrainsMono,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 4.dp),
                                color = when (message.messageLevel().name) {
                                    "ERROR" -> MaterialTheme.colorScheme.error
                                    "WARNING" -> MaterialTheme.colorScheme.secondary
                                    else -> MaterialTheme.colorScheme.onSurface
                                }
                            )
                        }
                    }
                }

                if (state.consoleMessages.isEmpty()) {
                    Text(
                        text = stringResource(R.string.webview_no_console_messages),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp)
                    )
                }
            }
        }
    }
}

/**
 * The policy every artifact and preview document runs under: inline script and
 * style work, the app's bundled assets (https://rikkahub.local) load, and every network sink
 * (fetch/XHR/WebSocket, remote images, form posts, a <base> redirect) is blocked.
 */
private const val ARTIFACT_CSP_META = "<meta http-equiv=\"Content-Security-Policy\" content=\"" +
    "default-src 'none'; " +
    "script-src 'unsafe-inline' https://rikkahub.local; " +
    "style-src 'unsafe-inline' https://rikkahub.local; " +
    "img-src data: blob: https://*.rikkahub.local; " +
    "media-src data: blob:; " +
    "font-src data: https://rikkahub.local; " +
    "connect-src 'none'; " +
    "form-action 'none'; " +
    "base-uri 'none'\">"

/**
 * The one wrapper for every page the model wrote (an artifact, the ```html preview and its
 * full-screen view, a mermaid diagram): [ARTIFACT_CSP_META] and the sink guard
 * ([me.rerere.rikkahub.utils.WEB_SINK_GUARD]: no WebRTC, WebSocket(Stream), WebTransport,
 * EventSource, beacon or DNS prefetch) start the document, right after the wrapper's own
 * `<!doctype html>`, before any model text. Not after the first `<head`: the model writes that
 * text, and a `<!--<head>-->`, a `<header>` or a script before the head used to put the policy
 * in a comment, in the body or after the script. A meta or script before `<html>` lands in the
 * implicit head. The model's leading BOM, whitespace and doctype are dropped, so the page renders
 * in standards mode whatever came before its doctype (anything else before it, a comment or
 * `<?xml?>`, stays model text; the page is in standards mode either way). Always added (a page's
 * own policy can only narrow ours); idempotent.
 */
internal fun withArtifactCsp(html: String): String {
    val prelude = ARTIFACT_CSP_META + me.rerere.rikkahub.utils.WEB_SINK_GUARD
    var body = html.trimStart { it.isWhitespace() || it == '\uFEFF' }
    LEADING_DOCTYPE.find(body)?.let { body = body.substring(it.range.last + 1) }
    // Already wrapped (a cached copy is wrapped again on load): ours is replaced, not stacked.
    if (body.startsWith(prelude)) body = body.substring(prelude.length)
    return "<!doctype html>" + prelude + body
}

private val LEADING_DOCTYPE = Regex("^<!doctype[^>]*>", RegexOption.IGNORE_CASE)

/** The inline ```html / ```svg preview document: the same policy as a saved artifact. */
internal fun codePreviewDocument(code: String, language: String): String = withArtifactCsp(
    if (language == "svg") {
        """<!DOCTYPE html><html><body style="margin:0;display:flex;justify-content:center;align-items:center;min-height:100vh;">$code</body></html>"""
    } else {
        code
    },
)

/** Each preview gets its own origin, so one model-written page cannot read another's storage. */
internal fun codePreviewBaseUrl(code: String): String {
    val digest = java.security.MessageDigest.getInstance("SHA-256").digest(code.toByteArray())
    val hash = digest.take(12).joinToString("") { "%02x".format(it) }
    return "https://${me.rerere.rikkahub.ui.components.webview.webViewOriginHost(hash)}.rikkahub.local"
}

/**
 * "Save as PDF": the page on screen (a reply preview in mark.html's print theme, or an artifact)
 * printed straight to a new PDF in Documents/Axon, which then opens. No print dialog.
 */
private suspend fun saveWebViewAsPdf(
    context: android.content.Context,
    view: android.webkit.WebView,
    pageTitle: String?,
    toaster: com.dokar.sonner.ToasterState,
    resources: android.content.res.Resources,
) {
    val name = pageTitle?.takeIf { it.isNotBlank() && !it.startsWith("http") } ?: "Page"
    val saved = try {
        val bytes = me.rerere.rikkahub.data.documents.printWebViewToPdf(context, view, name)
        withContext(Dispatchers.IO) {
            me.rerere.rikkahub.data.documents.DocOutput.save(context, name, me.rerere.rikkahub.data.documents.DocFormat.PDF, bytes)
        }
    } catch (e: me.rerere.rikkahub.data.documents.DocEngineException) {
        android.util.Log.w("WebViewPage", "Save as PDF failed: ${e.code}", e)
        null
    } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
        android.util.Log.w("WebViewPage", "Save as PDF timed out", e)
        null
    } catch (e: java.io.IOException) {
        android.util.Log.w("WebViewPage", "Save as PDF not saved", e)
        null
    }
    if (saved == null) {
        toaster.show(resources.getString(R.string.save_pdf_failed), type = com.dokar.sonner.ToastType.Error)
        return
    }
    toaster.show(resources.getString(R.string.saved_pdf_to, java.io.File(saved.path).name), type = com.dokar.sonner.ToastType.Success)
    me.rerere.rikkahub.data.documents.openSavedDocument(context, saved)
}
