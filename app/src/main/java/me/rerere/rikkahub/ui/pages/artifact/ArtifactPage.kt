package me.rerere.rikkahub.ui.pages.artifact

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.ui.layout.ContentScale
import me.rerere.rikkahub.ui.components.ui.EmptyState
import android.content.Context
import android.content.Intent
import android.text.format.DateUtils
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkahub.ui.components.ui.AppTextField
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.History
import me.rerere.hugeicons.stroke.Home01
import me.rerere.hugeicons.stroke.MoreVertical
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.hugeicons.stroke.Pin
import me.rerere.hugeicons.stroke.PinOff
import me.rerere.hugeicons.stroke.Search01
import me.rerere.hugeicons.stroke.Share08
import me.rerere.hugeicons.stroke.WebDesign01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.db.dao.ArtifactSummary
import me.rerere.rikkahub.data.db.entity.ArtifactEntity
import me.rerere.rikkahub.ui.components.message.tools.ARTIFACT_KIND_SVG
import me.rerere.rikkahub.ui.components.message.tools.ARTIFACT_MAX_PREVIEW_CHARS
import me.rerere.rikkahub.ui.components.message.tools.artifactPreviewHtml
import me.rerere.rikkahub.ui.components.webview.WebViewContentCache
import me.rerere.rikkahub.ui.components.webview.webViewOriginHost
import me.rerere.rikkahub.ui.pages.chat.DiffChunk
import me.rerere.rikkahub.ui.pages.chat.diffAnnotatedString
import me.rerere.rikkahub.ui.pages.chat.wordDiff
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.utils.plus
import org.koin.androidx.compose.koinViewModel
import me.rerere.rikkahub.ui.components.ui.AppCard
import me.rerere.rikkahub.ui.components.ui.AppDangerButton
import me.rerere.rikkahub.ui.components.ui.AppDropdownMenu
import me.rerere.rikkahub.ui.components.ui.AppMenuItem
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.theme.appSurfaces

/**
 * Artifacts round - the saved-artifact gallery: artifacts produced in chat (HTML/SVG from
 * JS skills or eval_javascript) that the user saved from the preview sheet. Tap = open
 * full-screen (they run offline: JS + localStorage are enabled); per-row actions pin,
 * share, rename and delete. This is the "apps you keep" surface - a micro-app built in
 * chat lives here and keeps working.
 */

/** Ultra round - largest document we still diff inline (LCS is quadratic in words). */
private const val ARTIFACT_DIFF_MAX_CHARS = 32_000

@Composable
internal fun ArtifactGallery(
    padding: PaddingValues,
    snackbarHostState: SnackbarHostState,
    scope: CoroutineScope,
    vm: ArtifactVM = koinViewModel(),
) {
    val navController = LocalNavController.current
    val context = LocalContext.current
    val artifacts = vm.artifacts.collectAsStateWithLifecycle().value

    var query by rememberSaveable { mutableStateOf("") }
    val visible = remember(artifacts, query) {
        if (query.isBlank()) {
            artifacts
        } else {
            artifacts.filter {
                it.title.contains(query, ignoreCase = true) ||
                    it.kind.contains(query, ignoreCase = true) ||
                    it.source.contains(query, ignoreCase = true)
            }
        }
    }
    var renameTarget by remember { mutableStateOf<ArtifactSummary?>(null) }
    var renameText by remember { mutableStateOf("") }
    var deleteTarget by remember { mutableStateOf<ArtifactSummary?>(null) }
    var historyTarget by remember { mutableStateOf<ArtifactSummary?>(null) }
    var historyChain by remember { mutableStateOf<List<ArtifactEntity>>(emptyList()) }
    var tooLargeShare by remember { mutableStateOf<ArtifactSummary?>(null) }
    var diffTarget by remember { mutableStateOf<ArtifactEntity?>(null) }
    var diffBase by remember { mutableStateOf<ArtifactEntity?>(null) }
    var diffChunks by remember { mutableStateOf<List<DiffChunk>>(emptyList()) }
    var diffTooLarge by remember { mutableStateOf(false) }
    var showDeleteUnpinned by remember { mutableStateOf(false) }
    LaunchedEffect(historyTarget?.id) {
        historyChain = historyTarget?.let { vm.chainOf(it.id) } ?: emptyList()
    }

    // Ultra round - version compare: diff the picked revision against the captured current
    // head off the main thread. Oversized documents fall back to a size note (word-level
    // LCS is quadratic; the shared chat diff util is intentionally capped for small texts).
    LaunchedEffect(diffTarget?.id, diffBase?.id) {
        val target = diffTarget ?: return@LaunchedEffect
        val head = diffBase ?: return@LaunchedEffect
        if (target.content.length > ARTIFACT_DIFF_MAX_CHARS || head.content.length > ARTIFACT_DIFF_MAX_CHARS) {
            diffTooLarge = true
            diffChunks = emptyList()
        } else {
            diffTooLarge = false
            diffChunks = withContext(Dispatchers.Default) { wordDiff(target.content, head.content) }
        }
    }
    val shareFailedText = stringResource(R.string.artifact_share_failed)

    if (artifacts.isEmpty()) {
        EmptyState(
            icon = HugeIcons.WebDesign01,
            text = stringResource(R.string.artifact_gallery_empty),
            modifier = Modifier.padding(padding),
        )
    } else {
        // U3 - the gallery is a grid of pictures (each page's own, once it has been shown).
        LazyVerticalGrid(
            columns = GridCells.Adaptive(minSize = 136.dp),
            contentPadding = padding + PaddingValues(vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            item(key = "search", span = { GridItemSpan(maxLineSpan) }) {
                AppTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text(stringResource(R.string.artifact_search_hint)) },
                    leadingIcon = { Icon(HugeIcons.Search01, null) },
                    trailingIcon = {
                        if (query.isNotEmpty()) {
                            IconButton(onClick = { query = "" }) {
                                Icon(HugeIcons.Cancel01, stringResource(R.string.artifact_search_clear))
                            }
                        }
                    },
                    singleLine = true,
                    shape = MaterialTheme.shapes.large,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (visible.isEmpty()) {
                item(key = "no-results", span = { GridItemSpan(maxLineSpan) }) {
                    Text(
                        text = stringResource(R.string.artifact_search_empty),
                        textAlign = TextAlign.Center,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(24.dp),
                    )
                }
            }
            items(visible, key = { it.id }) { item ->
                ArtifactCard(
                    item = item,
                    onOpen = {
                        if (item.contentLength > ARTIFACT_MAX_PREVIEW_CHARS) {
                            // Over the preview cap - offer Share instead of a dead end.
                            tooLargeShare = item
                        } else {
                            scope.launch {
                                // Perf - the feed carries no content; load the full row on demand.
                                val full = vm.getById(item.id) ?: return@launch
                                val html = artifactPreviewHtml(full.kind, full.content)
                                val contentId = withContext(Dispatchers.IO) {
                                    WebViewContentCache.store(context.cacheDir, html)
                                }
                                navController.navigate(
                                    Screen.WebView(
                                        contentId = contentId,
                                        storageHost = webViewOriginHost(item.id),
                                        artifactId = item.id,
                                    )
                                )
                            }
                        }
                    },
                    onTogglePin = { vm.setPinned(item.id, !item.pinned) },
                    onShare = {
                        scope.launch {
                            val full = vm.getById(item.id) ?: return@launch
                            val ok = shareArtifact(context, full.title, full.kind, full.content)
                            if (!ok) snackbarHostState.showSnackbar(shareFailedText)
                        }
                    },
                    onRename = {
                        renameTarget = item
                        renameText = item.title
                    },
                    onDelete = { deleteTarget = item },
                    onHistory = { historyTarget = item },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (visible.isNotEmpty()) {
                item(key = "gallery-stats", span = { GridItemSpan(maxLineSpan) }) {
                    GalleryStatsFooter(
                        count = artifacts.size,
                        totalBytes = artifacts.sumOf { it.contentLength.toLong() },
                        canDeleteUnpinned = artifacts.any { !it.pinned },
                        onDeleteUnpinned = { showDeleteUnpinned = true },
                    )
                }
            }
        }
    }

    renameTarget?.let { target ->
        AlertDialog(
            containerColor = MaterialTheme.appSurfaces.card,
            tonalElevation = 0.dp,
            onDismissRequest = { renameTarget = null },
            title = { Text(stringResource(R.string.artifact_rename)) },
            text = {
                AppTextField(
                    value = renameText,
                    onValueChange = { renameText = it.take(80) },
                    singleLine = true,
                    labelText = stringResource(R.string.artifact_rename_label),
                )
            },
            confirmButton = {
                AppPrimaryButton(
                    onClick = {
                        vm.rename(target.id, renameText.trim()) { err ->
                            if (err != null) {
                                scope.launch {
                                    snackbarHostState.showSnackbar(
                                        context.getString(
                                            R.string.artifact_rename_failed,
                                            err.message ?: err::class.simpleName.orEmpty(),
                                        )
                                    )
                                }
                            }
                        }
                        renameTarget = null
                    }
                ) {
                    Text(stringResource(R.string.confirm))
                }
            },
            dismissButton = {
                AppQuietButton(onClick = { renameTarget = null }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    historyTarget?.let { target ->
        AlertDialog(
            containerColor = MaterialTheme.appSurfaces.card,
            tonalElevation = 0.dp,
            onDismissRequest = { historyTarget = null },
            title = { Text(stringResource(R.string.artifact_history_title)) },
            text = {
                // UI-07: unbounded revision chains must scroll inside the dialog.
                Column(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    historyChain.forEach { revision ->
                        val isLatest = revision.id == target.id
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "v${revision.version}" + if (isLatest) {
                                        " · " + stringResource(R.string.artifact_history_latest)
                                    } else {
                                        ""
                                    },
                                    style = MaterialTheme.typography.titleSmall,
                                )
                                Text(
                                    text = pluralStringResource(
                                        R.plurals.artifact_card_meta,
                                        revision.content.length,
                                        revision.kind.uppercase(),
                                        revision.content.length,
                                        DateUtils.getRelativeTimeSpanString(revision.createdAt).toString(),
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (!isLatest) {
                                AppQuietButton(
                                    onClick = {
                                        diffBase = historyChain.firstOrNull()
                                        diffTarget = revision
                                        historyTarget = null
                                    }
                                ) {
                                    Text(stringResource(R.string.artifact_history_compare))
                                }
                                AppQuietButton(
                                    onClick = {
                                        vm.restore(revision)
                                        historyTarget = null
                                    }
                                ) {
                                    Text(stringResource(R.string.artifact_history_restore))
                                }
                            }
                            AppQuietButton(
                                onClick = {
                                    // Perf - html build + hashing + file IO stay off the main thread.
                                    scope.launch {
                                        val html = artifactPreviewHtml(revision.kind, revision.content)
                                        val contentId = withContext(Dispatchers.IO) {
                                            WebViewContentCache.store(context.cacheDir, html)
                                        }
                                        historyTarget = null
                                        navController.navigate(
                                            Screen.WebView(
                                                contentId = contentId,
                                                storageHost = webViewOriginHost(target.id),
                                                artifactId = target.id,
                                            )
                                        )
                                    }
                                }
                            ) {
                                Text(stringResource(R.string.artifact_history_open))
                            }
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                AppQuietButton(onClick = { historyTarget = null }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    deleteTarget?.let { target ->
        AlertDialog(
            containerColor = MaterialTheme.appSurfaces.card,
            tonalElevation = 0.dp,
            onDismissRequest = { deleteTarget = null },
            title = { Text(stringResource(R.string.artifact_delete)) },
            text = { Text(stringResource(R.string.artifact_delete_confirm)) },
            confirmButton = {
                AppDangerButton(
                    onClick = {
                        vm.delete(target.id) { chain, err ->
                            deleteTarget = null
                            scope.launch {
                                if (err != null) {
                                    snackbarHostState.showSnackbar(
                                        context.getString(
                                            R.string.artifact_delete_failed,
                                            err.message ?: err::class.simpleName.orEmpty(),
                                        )
                                    )
                                } else if (chain != null) {
                                    val result = snackbarHostState.showSnackbar(
                                        message = context.getString(R.string.artifact_deleted),
                                        actionLabel = context.getString(R.string.memory_undo_action),
                                        duration = SnackbarDuration.Long,
                                    )
                                    if (result == SnackbarResult.ActionPerformed) {
                                        vm.restoreChain(chain)
                                    }
                                }
                            }
                        }
                    }
                ) {
                    Text(stringResource(R.string.delete))
                }
            },
            dismissButton = {
                AppQuietButton(onClick = { deleteTarget = null }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    tooLargeShare?.let { target ->
        AlertDialog(
            containerColor = MaterialTheme.appSurfaces.card,
            tonalElevation = 0.dp,
            onDismissRequest = { tooLargeShare = null },
            title = { Text(stringResource(R.string.artifact_too_large_title)) },
            text = { Text(stringResource(R.string.artifact_too_large_share_hint)) },
            confirmButton = {
                AppPrimaryButton(
                    onClick = {
                        val id = target.id
                        tooLargeShare = null
                        scope.launch {
                            val full = vm.getById(id) ?: return@launch
                            val ok = shareArtifact(context, full.title, full.kind, full.content)
                            if (!ok) snackbarHostState.showSnackbar(shareFailedText)
                        }
                    }
                ) {
                    Text(stringResource(R.string.artifact_share))
                }
            },
            dismissButton = {
                AppQuietButton(onClick = { tooLargeShare = null }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    diffTarget?.let { target ->
        AlertDialog(
            containerColor = MaterialTheme.appSurfaces.card,
            tonalElevation = 0.dp,
            onDismissRequest = { diffTarget = null },
            title = { Text(stringResource(R.string.artifact_diff_title, target.version)) },
            text = {
                if (diffTooLarge) {
                    Text(
                        text = stringResource(
                            R.string.artifact_diff_too_large,
                            (target.content.length + 512) / 1024,
                            ((diffBase?.content?.length ?: 0) + 512) / 1024,
                        ),
                    )
                } else {
                    // One flowing text, as in the chat's regenerate diff.
                    val removed = SpanStyle(
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        background = MaterialTheme.colorScheme.errorContainer,
                        textDecoration = TextDecoration.LineThrough,
                    )
                    val added = SpanStyle(
                        color = MaterialTheme.appSurfaces.onAccentContainer,
                        background = MaterialTheme.appSurfaces.accentContainer,
                        textDecoration = TextDecoration.Underline,
                    )
                    val diffText = remember(diffChunks, removed, added) { diffAnnotatedString(diffChunks, removed, added) }
                    Column(
                        modifier = Modifier
                            .heightIn(max = 420.dp)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        Text(
                            text = diffText,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                AppQuietButton(onClick = { diffTarget = null }) {
                    Text(stringResource(R.string.diff_dialog_done))
                }
            },
        )
    }

    if (showDeleteUnpinned) {
        val unpinnedCount = artifacts.count { !it.pinned }
        AlertDialog(
            containerColor = MaterialTheme.appSurfaces.card,
            tonalElevation = 0.dp,
            onDismissRequest = { showDeleteUnpinned = false },
            title = { Text(stringResource(R.string.artifact_delete_unpinned_title)) },
            text = { Text(stringResource(R.string.artifact_delete_unpinned_confirm, unpinnedCount)) },
            confirmButton = {
                AppDangerButton(
                    onClick = {
                        showDeleteUnpinned = false
                        scope.launch {
                            val captured = vm.deleteAllUnpinned()
                            if (captured.isEmpty()) return@launch
                            val result = snackbarHostState.showSnackbar(
                                message = context.getString(R.string.artifact_deleted_unpinned, unpinnedCount),
                                actionLabel = context.getString(R.string.memory_undo_action),
                                duration = SnackbarDuration.Long,
                            )
                            if (result == SnackbarResult.ActionPerformed) {
                                vm.restoreChain(captured)
                            }
                        }
                    }
                ) {
                    Text(stringResource(R.string.delete))
                }
            },
            dismissButton = {
                AppQuietButton(onClick = { showDeleteUnpinned = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}

/** Ultra round - storage line under the gallery plus the bulk-cleanup entry point. */
@Composable
private fun GalleryStatsFooter(
    count: Int,
    totalBytes: Long,
    canDeleteUnpinned: Boolean,
    onDeleteUnpinned: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = stringResource(R.string.artifact_gallery_stats, count, formatBytes(totalBytes)),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (canDeleteUnpinned) {
            AppQuietButton(onClick = onDeleteUnpinned) {
                Text(stringResource(R.string.artifact_delete_unpinned))
            }
        }
    }
}

/** Compact human size for the gallery footer (locale-independent on purpose). */
private fun formatBytes(bytes: Long): String = when {
    bytes >= 1_048_576 -> String.format(java.util.Locale.US, "%.1f MB", bytes / 1_048_576.0)
    bytes >= 1024 -> "${bytes / 1024} KB"
    else -> "$bytes B"
}

/** One gallery tile: the page's picture (or its kind), title, kind and age, pin and menu. */
@Composable
private fun ArtifactCard(
    item: ArtifactSummary,
    onOpen: () -> Unit,
    onTogglePin: () -> Unit,
    onShare: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
    onHistory: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var menuExpanded by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val failedLabel = stringResource(R.string.artifact_shortcut_failed)
    val toaster = me.rerere.rikkahub.ui.context.LocalToaster.current
    val thumb = androidx.compose.runtime.produceState<File?>(null, item.id, item.updatedAt) {
        value = withContext(Dispatchers.IO) { ArtifactThumbs.fileFor(context, item.id) }
    }.value
    AppCard(onClick = onOpen, modifier = modifier, contentPadding = PaddingValues(0.dp)) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(4f / 3f)
                .background(MaterialTheme.appSurfaces.raised),
        ) {
            if (thumb != null) {
                coil3.compose.AsyncImage(
                    model = coil3.request.ImageRequest.Builder(context)
                        .data(thumb)
                        // A new picture for the same artifact replaces the old one on screen.
                        .memoryCacheKey("${thumb.path}:${thumb.lastModified()}")
                        .build(),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    alignment = Alignment.TopCenter,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Column(
                    modifier = Modifier.align(Alignment.Center),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(
                        imageVector = HugeIcons.WebDesign01,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.7f),
                        modifier = Modifier.size(28.dp),
                    )
                    Text(
                        text = item.kind.uppercase(),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, top = 6.dp, bottom = 4.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = item.title.ifBlank { stringResource(R.string.artifact_untitled) },
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = item.kind.uppercase() + (if (item.version > 1) " · v${item.version}" else "") +
                        " · " + DateUtils.getRelativeTimeSpanString(item.updatedAt).toString(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (item.pinned) {
                Icon(
                    imageVector = HugeIcons.Pin,
                    contentDescription = stringResource(R.string.artifact_unpin),
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(14.dp),
                )
            }
            Box {
                IconButton(onClick = { menuExpanded = true }) {
                    Icon(
                        HugeIcons.MoreVertical,
                        stringResource(R.string.accessibility_more_options),
                        modifier = Modifier.size(18.dp),
                    )
                }
                AppDropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
                    AppMenuItem(
                        text = { Text(stringResource(if (item.pinned) R.string.artifact_unpin else R.string.artifact_pin)) },
                        leadingIcon = { Icon(if (item.pinned) HugeIcons.PinOff else HugeIcons.Pin, null) },
                        onClick = {
                            menuExpanded = false
                            onTogglePin()
                        },
                    )
                    AppMenuItem(
                        text = { Text(stringResource(R.string.artifact_share)) },
                        leadingIcon = { Icon(HugeIcons.Share08, null) },
                        onClick = {
                            menuExpanded = false
                            onShare()
                        },
                    )
                    // U5 - on the home screen: one tap opens its newest version.
                    if (ArtifactShortcuts.supported(context)) {
                        AppMenuItem(
                            text = { Text(stringResource(R.string.artifact_add_to_home)) },
                            leadingIcon = { Icon(HugeIcons.Home01, null) },
                            onClick = {
                                menuExpanded = false
                                if (!ArtifactShortcuts.pin(context, item.id, item.title)) {
                                    toaster.show(failedLabel)
                                }
                            },
                        )
                    }
                    if (item.version > 1) {
                        AppMenuItem(
                            text = { Text(stringResource(R.string.artifact_history_title)) },
                            leadingIcon = { Icon(HugeIcons.History, null) },
                            onClick = {
                                menuExpanded = false
                                onHistory()
                            },
                        )
                    }
                    AppMenuItem(
                        text = { Text(stringResource(R.string.artifact_rename)) },
                        leadingIcon = { Icon(HugeIcons.PencilEdit01, null) },
                        onClick = {
                            menuExpanded = false
                            onRename()
                        },
                    )
                    AppMenuItem(
                        destructive = true,
                        text = { Text(stringResource(R.string.artifact_delete)) },
                        leadingIcon = { Icon(HugeIcons.Delete01, null) },
                        onClick = {
                            menuExpanded = false
                            onDelete()
                        },
                    )
                }
            }
        }
    }
}

/**
 * Write the artifact to a cache file (on IO) and hand it to the system share sheet (from the
 * caller's thread, the main one). False when either step failed (logged).
 */
internal suspend fun shareArtifact(context: Context, title: String, kind: String, content: String): Boolean = try {
    val isSvg = kind == ARTIFACT_KIND_SVG
    val extension = if (isSvg) "svg" else "html"
    val mime = if (isSvg) "image/svg+xml" else "text/html"
    val slug = title.ifBlank { "artifact" }
        .replace(Regex("[^A-Za-z0-9._ -]"), "_")
        .take(40)
        .ifBlank { "artifact" }
    val uri = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "artifact-share").apply { mkdirs() }
        val file = File(dir, "$slug.$extension")
        file.writeText(content)
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    }
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = mime
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(intent, null))
    true
} catch (e: kotlinx.coroutines.CancellationException) {
    throw e
} catch (e: Exception) {
    android.util.Log.w("ArtifactPage", "artifact share failed", e)
    false
}
