package me.rerere.rikkahub.ui.pages.setting

import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Image02
import me.rerere.hugeicons.stroke.Clean
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.ImageUpload
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.items
import androidx.compose.foundation.lazy.staggeredgrid.rememberLazyStaggeredGridState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import android.util.Log
import androidx.compose.ui.platform.LocalResources
import coil3.compose.AsyncImage
import com.dokar.sonner.ToasterDefaults
import kotlin.time.Duration.Companion.milliseconds
import me.rerere.rikkahub.AppScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.db.entity.ManagedFileEntity
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.chat.ChatDraftStore
import me.rerere.rikkahub.service.QueuedInputStore
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.files.CleanResult
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.collectFileNames
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.ui.components.ui.AppCard
import me.rerere.rikkahub.ui.components.ui.AppPage
import me.rerere.rikkahub.ui.components.ui.EmptyState
import me.rerere.rikkahub.ui.components.ui.AppConfirmDialog
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.utils.fileSizeToString
import me.rerere.rikkahub.utils.plus
import org.koin.compose.koinInject
import java.io.File
import java.util.concurrent.TimeUnit
import me.rerere.rikkahub.ui.components.ui.AppBottomSheet
import me.rerere.rikkahub.ui.components.ui.AppQuietButton

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingFilesPage(
    filesManager: FilesManager = koinInject(),
    conversationRepo: ConversationRepository = koinInject(),
    settingsStore: SettingsStore = koinInject(),
    draftStore: ChatDraftStore = koinInject(),
    appScope: AppScope = koinInject(),
    queuedInputStore: QueuedInputStore = koinInject(),
) {
    val gridState = rememberLazyStaggeredGridState()
    val scope = rememberCoroutineScope()
    val toaster = LocalToaster.current
    val resources = LocalResources.current

    // 预先获取字符串资源
    val deletedToast = stringResource(R.string.setting_files_page_deleted_toast)
    val deleteFailedToast = stringResource(R.string.setting_files_page_delete_failed_toast)
    val cleanFailedToast = stringResource(R.string.setting_files_page_clean_failed_toast)
    val undoLabel = stringResource(R.string.chat_delete_undo_action)
    val nothingToRestore = stringResource(R.string.setting_files_page_clean_nothing_to_restore)

    var selectedFolder by remember { mutableStateOf(FileFolders.UPLOAD) }
    var pendingDelete by remember { mutableStateOf<ManagedFileEntity?>(null) }
    var showCleanSheet by remember { mutableStateOf(false) }
    var pendingCleanConfirm by remember { mutableStateOf(false) }
    var selectedCleanRange by remember { mutableStateOf(CleanRange.DAYS_7) }
    val files by remember(filesManager, selectedFolder) { filesManager.observe(selectedFolder) }.collectAsStateWithLifecycle(initialValue = emptyList())

    if (pendingDelete != null) {
        val target = pendingDelete!!
        AppConfirmDialog(
            show = true,
            title = stringResource(R.string.setting_files_page_delete_file_title),
            confirmText = stringResource(R.string.setting_files_page_delete_action),
            dismissText = stringResource(R.string.setting_files_page_cancel_action),
            onConfirm = {
                scope.launch {
                    val ok = filesManager.delete(target.id, deleteFromDisk = true)
                    if (ok) {
                        toaster.show(deletedToast)
                    } else {
                        toaster.show(deleteFailedToast)
                    }
                    pendingDelete = null
                }
            },
            onDismiss = { pendingDelete = null },
            destructive = true,
            text = { Text(target.displayName) },
        )
    }

    if (showCleanSheet) {
        val sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        )
        AppBottomSheet(
            onDismissRequest = { showCleanSheet = false },
            sheetState = sheetState,
        ) {
            CleanFilesSheet(
                selectedRange = selectedCleanRange,
                onRangeSelected = { selectedCleanRange = it },
                // L09-11 - the purge is irreversible; the sheet's button only opens the
                // confirm dialog below now (the single-file delete was already guarded).
                onClean = { pendingCleanConfirm = true },
            )
        }
    }

    // L09-11 - confirm with the folder and range named before the purge runs.
    if (pendingCleanConfirm) {
        val rangeLabel = selectedCleanRange.days?.let {
            stringResource(R.string.setting_files_page_clean_older_than_days, it)
        } ?: stringResource(R.string.setting_files_page_clean_all)
        AppConfirmDialog(
            show = true,
            title = stringResource(R.string.setting_files_page_clean_title),
            confirmText = stringResource(R.string.setting_files_page_clean_action),
            dismissText = stringResource(R.string.cancel),
            onConfirm = {
                pendingCleanConfirm = false
                showCleanSheet = false
                // On the app scope: leaving the page must not cut a clean short or its Undo off.
                appScope.launch {
                    val result = runCatching {
                        cleanKeepingInUse(filesManager, conversationRepo, settingsStore, draftStore, queuedInputStore, selectedFolder, selectedCleanRange.days)
                    }.onFailure { Log.e("SettingFilesPage", "clean failed", it) }.getOrNull()
                    if (result == null) {
                        toaster.show(cleanFailedToast)
                    } else {
                        toaster.show(
                            message = resources.getString(R.string.setting_files_page_cleaned_detail, result.removed, result.keptInUse),
                            action = if (result.removed == 0) null else com.dokar.sonner.TextToastAction(
                                text = undoLabel,
                                onClick = { toast ->
                                    appScope.launch {
                                        // A late tap after the purge brings nothing back: say so.
                                        if (filesManager.restoreCleaned(result) == 0) toaster.show(nothingToRestore)
                                    }
                                    toaster.dismiss(toast)
                                },
                            ),
                            // The Undo ends a little before the chat trash purges the files (a swipe dismisses it).
                            duration = if (result.removed == 0) ToasterDefaults.DurationDefault else FilesManager.CLEAN_UNDO_TOAST_MS.milliseconds,
                        )
                    }
                }
            },
            onDismiss = { pendingCleanConfirm = false },
            destructive = true,
            text = {
                Text(
                    stringResource(
                        R.string.setting_files_page_clean_confirm_range,
                        folderDisplayName(selectedFolder),
                        rangeLabel,
                    )
                )
            },
        )
    }

    AppPage(
        title = stringResource(R.string.setting_files_page_title),
        actions = {
            IconButton(
                onClick = { showCleanSheet = true },
                enabled = files.isNotEmpty(),
            ) {
                Icon(
                    imageVector = HugeIcons.Clean,
                    contentDescription = stringResource(R.string.setting_files_page_clean_content_description),
                )
            }
        },
    ) { padding ->
        if (files.isEmpty()) {
            EmptyState(
                icon = HugeIcons.ImageUpload,
                text = stringResource(R.string.setting_files_page_no_files),
                modifier = Modifier.padding(padding),
            )
        } else {
            LazyVerticalStaggeredGrid(
                modifier = Modifier.fillMaxSize(),
                contentPadding = padding + PaddingValues(vertical = 16.dp),
                verticalItemSpacing = 8.dp,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                state = gridState,
                columns = StaggeredGridCells.Fixed(2)
            ) {
                items(files, key = { it.id }) { file ->
                    FileItem(
                        file = file,
                        fileOnDisk = filesManager.getFile(file),
                        onDelete = { pendingDelete = file }
                    )
                }
            }
        }
    }
}

/**
 * Cleans [folder] of files older than [days] (all when null) that no chat, draft, kept queued
 * message or setting names.
 */
private suspend fun cleanKeepingInUse(
    filesManager: FilesManager,
    conversationRepo: ConversationRepository,
    settingsStore: SettingsStore,
    draftStore: ChatDraftStore,
    queuedInputStore: QueuedInputStore,
    folder: String,
    days: Int?,
): CleanResult {
    // Avatars, backgrounds, teammate photos and his own avatar live in the settings.
    val settings = settingsStore.settingsFlowRaw.first()
    check(!settings.init) { "settings not readable" }
    val inUse = HashSet(conversationRepo.referencedFileNames())
    collectFileNames(JsonInstant.encodeToString(settings), inUse)
    draftStore.allDraftParts().forEach { collectFileNames(it, inUse) }
    // A message queued before the app closed comes back on the next open, with its attachment.
    queuedInputStore.allParts().forEach { collectFileNames(it, inUse) }
    return filesManager.cleanUnused(
        folder = folder,
        cutoffMillis = days?.let { System.currentTimeMillis() - TimeUnit.DAYS.toMillis(it.toLong()) },
        inUse = inUse,
    )
}

private enum class CleanRange(val days: Int?) {
    DAYS_7(7),
    DAYS_14(14),
    DAYS_30(30),
    ALL(null),
}

@Composable
private fun CleanFilesSheet(
    selectedRange: CleanRange,
    onRangeSelected: (CleanRange) -> Unit,
    onClean: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 24.dp)
            .padding(bottom = 16.dp),
    ) {
        Text(
            text = stringResource(R.string.setting_files_page_clean_title),
            style = MaterialTheme.typography.headlineSmall,
        )
        Text(
            text = stringResource(R.string.setting_files_page_clean_range_description),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 8.dp, bottom = 12.dp),
        )

        CleanRange.entries.forEach { range ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onRangeSelected(range) }
                    .padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(
                    selected = selectedRange == range,
                    onClick = { onRangeSelected(range) },
                )
                Text(
                    text = range.days?.let {
                        stringResource(R.string.setting_files_page_clean_older_than_days, it)
                    } ?: stringResource(R.string.setting_files_page_clean_all),
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.padding(start = 8.dp),
                )
            }
        }

        AppQuietButton(
            onClick = onClean,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 8.dp),
            accent = true,
        ) {
            Text(stringResource(R.string.setting_files_page_clean_action))
        }
    }
}

@Composable
private fun folderDisplayName(folder: String): String = when (folder) {
    FileFolders.UPLOAD -> stringResource(R.string.setting_files_page_folder_upload)
    else -> folder
}

@Composable
private fun FileItem(
    file: ManagedFileEntity,
    fileOnDisk: File,
    onDelete: () -> Unit,
) {
    AppCard(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(0.dp),
    ) {
        Column {
            Box(
                modifier = Modifier.fillMaxWidth()
            ) {
                if (file.mimeType.startsWith("image/")) {
                    AsyncImage(
                        model = fileOnDisk,
                        contentDescription = file.displayName,
                        modifier = Modifier
                            .fillMaxWidth()
                            .aspectRatio(4f / 3f),
                        contentScale = ContentScale.Crop
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .aspectRatio(4f / 3f),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = HugeIcons.Image02,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                IconButton(
                    onClick = onDelete,
                    modifier = Modifier.align(Alignment.TopEnd)
                ) {
                    Icon(
                        HugeIcons.Delete01,
                        contentDescription = stringResource(R.string.setting_files_page_delete_content_description)
                    )
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(12.dp)
            ) {
                Text(
                    text = file.displayName,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = file.mimeType,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = file.sizeBytes.fileSizeToString(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
