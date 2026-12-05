package me.rerere.rikkahub.ui.pages.extensions.workspace

import androidx.compose.material3.LoadingIndicator
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.sp
import com.dokar.sonner.ToastType
import kotlinx.coroutines.launch
import me.rerere.highlight.LocalCodeHighlighter
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.ui.components.richtext.HighlightCodeVisualTransformation
import me.rerere.rikkahub.ui.components.webview.WebView
import me.rerere.rikkahub.ui.components.webview.rememberWebViewState
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.theme.JetbrainsMono
import me.rerere.rikkahub.ui.theme.LocalDarkMode
import me.rerere.rikkahub.ui.theme.appSurfaces
import me.rerere.rikkahub.utils.minus
import me.rerere.rikkahub.R
import androidx.compose.ui.res.stringResource
import me.rerere.workspace.WorkspaceStorageArea
import org.koin.compose.koinInject
import me.rerere.rikkahub.ui.components.ui.AppDangerButton
import me.rerere.rikkahub.ui.components.ui.AppPage
import me.rerere.rikkahub.ui.components.ui.AppPageDefaults
import me.rerere.rikkahub.ui.components.ui.AppQuietButton

/**
 * 工作区文本文件编辑/预览页.
 *
 * FILES 区文件可编辑并保存; LINUX (rootfs) 区文件仅只读预览 (readOnly), 避免误改系统文件.
 */
@Composable
fun WorkspaceFileEditorPage(
    id: String,
    area: WorkspaceStorageArea,
    path: String,
) {
    val repository = koinInject<WorkspaceRepository>()
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    val editable = area == WorkspaceStorageArea.FILES
    val fileName = path.substringAfterLast('/').ifBlank { path }
    val extension = fileName.substringAfterLast('.', "").lowercase()
    val supportsPreview = extension in setOf("html", "htm", "svg")
    var showPreview by rememberSaveable(id, area, path) { mutableStateOf(supportsPreview) }
    // Z1-A minor: a preview reaches no network unless he taps "Allow network" (a page-steered
    // model could write a workspace .html that beacons when he opens it).
    var allowNetwork by rememberSaveable(id, area, path) { mutableStateOf(false) }

    // improvement I5.2 - syntax highlighting via the shared transformation (the same class
    // the assistant JSON editor uses). Files with no known grammar stay plain text.
    val highlighter = LocalCodeHighlighter.current
    val darkMode = LocalDarkMode.current
    val highlightTransformation = remember(fileName, highlighter, darkMode) {
        workspaceHighlightLanguage(fileName, highlighter)?.let { language ->
            HighlightCodeVisualTransformation(
                language = language,
                highlighter = highlighter,
                darkMode = darkMode,
            )
        }
    }

    // improvement I5.2 - value-based field: the state-based TextField API cannot carry
    // AnnotatedString spans (no visualTransformation), which syntax colors need.
    var textFieldValue by rememberSaveable(stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(""))
    }
    var loading by remember { mutableStateOf(true) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    // Unsaved-changes guard: remember the loaded (or last saved) text and
    // confirm before leaving when it changed.
    var originalText by remember { mutableStateOf("") }
    var showDiscardDialog by remember { mutableStateOf(false) }
    val navController = LocalNavController.current
    val savedLabel = stringResource(R.string.workspace_editor_saved)
    val saveFailedLabel = stringResource(R.string.workspace_editor_save_failed)
    val loadFailedLabel = stringResource(R.string.workspace_editor_load_failed)

    LaunchedEffect(id, area, path) {
        loading = true
        loadError = null
        runCatching {
            repository.readTextForPreview(id, area, path)
        }.onSuccess { content ->
            textFieldValue = TextFieldValue(content, TextRange(content.length))
            originalText = content
            loading = false
        }.onFailure {
            loadError = it.message ?: loadFailedLabel
            loading = false
        }
    }

    val dirty = editable && !loading && loadError == null && textFieldValue.text != originalText
    val attemptLeave: () -> Unit = {
        if (dirty) showDiscardDialog = true else navController.popBackStack()
    }
    BackHandler(enabled = dirty) { showDiscardDialog = true }

    AppPage(
        title = fileName,
        compact = true,
        navigationIcon = {
            // The stock BackButton pops unconditionally; guard it.
            IconButton(onClick = { attemptLeave() }) {
                Icon(
                    imageVector = HugeIcons.ArrowLeft01,
                    contentDescription = stringResource(R.string.back),
                )
            }
        },
        actions = {
            if (showPreview && supportsPreview && !allowNetwork && !loading && loadError == null) {
                AppQuietButton(onClick = { allowNetwork = true }) {
                    Text(stringResource(R.string.workspace_editor_allow_network))
                }
            }
            if (supportsPreview && !loading && loadError == null) {
                AppQuietButton(onClick = { showPreview = !showPreview }) {
                    // Localized tab label (was hardcoded Chinese).
                    Text(
                        stringResource(
                            if (showPreview) R.string.workspace_editor_source
                            else R.string.workspace_editor_preview
                        )
                    )
                }
            }
            if (editable && !loading && loadError == null) {
                AppQuietButton(
                    onClick = {
                        if (saving) return@AppQuietButton
                        saving = true
                        scope.launch {
                            runCatching {
                                repository.writeText(
                                    id = id,
                                    path = path,
                                    text = textFieldValue.text,
                                    overwrite = true,
                                )
                            }.onSuccess {
                                originalText = textFieldValue.text
                                toaster.show(savedLabel, type = ToastType.Success)
                            }.onFailure {
                                toaster.show(it.message ?: saveFailedLabel, type = ToastType.Error)
                            }
                            saving = false
                        }
                    },
                    // Save only lights up when something changed.
                    enabled = !saving && dirty,
                    accent = true,
                ) {
                    Text(stringResource(R.string.workspace_editor_save))
                }
            }
        },
    ) { padding ->
        // The editor and the preview are full-bleed: the bar, the insets and the keyboard from
        // AppPage's padding, without the page margin.
        val fullBleed = padding - PaddingValues(horizontal = AppPageDefaults.HorizontalPadding)
        when {
            loading -> Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentAlignment = Alignment.Center,
            ) {
                LoadingIndicator()
            }

            loadError != null -> Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(vertical = 16.dp),
            ) {
                Text(
                    text = loadError ?: "",
                    color = MaterialTheme.colorScheme.error,
                )
            }

            // A new WebView when he allows the network, so its settings and the page are read again.
            showPreview -> androidx.compose.runtime.key(allowNetwork) {
                WorkspaceWebPreview(
                    content = textFieldValue.text,
                    isSvg = extension == "svg",
                    allowNetwork = allowNetwork,
                    modifier = Modifier.fillMaxSize().padding(fullBleed),
                )
            }

            else -> TextField(
                value = textFieldValue,
                onValueChange = { textFieldValue = it },
                modifier = Modifier
                    .fillMaxSize()
                    .padding(fullBleed),
                readOnly = !editable,
                textStyle = LocalTextStyle.current.copy(
                    fontFamily = JetbrainsMono,
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                ),
                visualTransformation = highlightTransformation ?: VisualTransformation.None,
            )
        }
    }

    if (showDiscardDialog) {
        AlertDialog(
            onDismissRequest = { showDiscardDialog = false },
            containerColor = MaterialTheme.appSurfaces.card,
            tonalElevation = 0.dp,
            title = { Text(stringResource(R.string.workspace_editor_discard_title)) },
            text = { Text(stringResource(R.string.workspace_editor_discard_body)) },
            confirmButton = {
                AppDangerButton(onClick = {
                    showDiscardDialog = false
                    navController.popBackStack()
                }) { Text(stringResource(R.string.workspace_editor_discard_confirm)) }
            },
            dismissButton = {
                AppQuietButton(onClick = { showDiscardDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}

@Composable
private fun WorkspaceWebPreview(
    content: String,
    isSvg: Boolean,
    allowNetwork: Boolean,
    modifier: Modifier = Modifier,
) {
    val state = rememberWebViewState(
        data = if (allowNetwork || isSvg) content else withPreviewCsp(content),
        baseUrl = "https://workspace-preview.invalid/",
        mimeType = if (isSvg) "image/svg+xml" else "text/html",
        settings = {
            allowFileAccess = false
            allowContentAccess = false
            builtInZoomControls = true
            displayZoomControls = false
            useWideViewPort = true
            loadWithOverviewMode = true
            blockNetworkLoads = !allowNetwork
        },
    )
    WebView(state = state, modifier = modifier)
}

/** What a workspace preview may load without "Allow network": its own inline code, styles and data: pictures. */
internal const val WORKSPACE_PREVIEW_CSP =
    "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline' data:; img-src data: blob:; " +
        "font-src data:; media-src data: blob:; connect-src 'none'; form-action 'none'; frame-src 'none'"

/**
 * Z1-A minor: [html] with [WORKSPACE_PREVIEW_CSP] as the first thing in its head, so nothing in
 * the page (a fetch, a beacon, an image, a form, a frame) reaches the network.
 */
internal fun withPreviewCsp(html: String): String {
    val meta = "<meta http-equiv=\"Content-Security-Policy\" content=\"$WORKSPACE_PREVIEW_CSP\">"
    val head = Regex("(?i)<head(\\s[^>]*)?>").find(html)
    return if (head != null) html.substring(0, head.range.last + 1) + meta + html.substring(head.range.last + 1) else meta + html
}
