package me.rerere.rikkahub.ui.pages.backup.tabs

import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.AlertCircle
import me.rerere.hugeicons.stroke.Clock01
import me.rerere.hugeicons.stroke.Database02
import me.rerere.hugeicons.stroke.FileImport
import me.rerere.hugeicons.stroke.Folder01
import me.rerere.hugeicons.stroke.MoreVertical
import me.rerere.hugeicons.stroke.Notification01
import me.rerere.hugeicons.stroke.Search01
import me.rerere.hugeicons.stroke.Shield01
import me.rerere.hugeicons.stroke.ShieldCheck
import me.rerere.hugeicons.stroke.Tick02
import me.rerere.hugeicons.stroke.Upload02
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dokar.sonner.ToastType
import kotlinx.coroutines.launch
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.WebDavConfig
import me.rerere.rikkahub.data.sync.AutoSnapshotPolicy
import me.rerere.rikkahub.data.sync.AutoSnapshotRunner
import me.rerere.rikkahub.data.sync.BackupCipher
import me.rerere.rikkahub.data.sync.NoSafetyCopyException
import me.rerere.rikkahub.data.sync.BackupManager
import me.rerere.rikkahub.data.sync.ReplacedCopy
import me.rerere.rikkahub.data.db.CorruptDatabaseQuarantine
import me.rerere.rikkahub.data.sync.RestorePreview
import me.rerere.rikkahub.data.sync.safeBackupHealthy
import me.rerere.rikkahub.data.sync.safeBackupOffPhoneStale
import me.rerere.rikkahub.ui.components.ui.AppBottomSheet
import me.rerere.rikkahub.ui.components.ui.AppCard
import me.rerere.rikkahub.ui.components.ui.AppCardGroup
import me.rerere.rikkahub.ui.components.ui.AppConfirmDialog
import me.rerere.rikkahub.ui.components.ui.AppDangerButton
import me.rerere.rikkahub.ui.components.ui.AppDropdownMenu
import me.rerere.rikkahub.ui.components.ui.AppFilterChip
import me.rerere.rikkahub.ui.components.ui.AppMenuItem
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.components.ui.AppRowIcon
import me.rerere.rikkahub.ui.components.ui.AppRowIconSize
import me.rerere.rikkahub.ui.components.ui.AppTextField
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.pages.backup.BackupVM
import me.rerere.rikkahub.ui.pages.backup.components.BackupItemsPicker
import me.rerere.rikkahub.ui.theme.appSurfaces
import me.rerere.rikkahub.utils.fileSizeToString
import me.rerere.rikkahub.utils.plus
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private const val TAG = "BackupHome"

// restore/browse copies used to stream a user-picked archive into the
// cache unbounded: a crafted multi-GB "backup" filled the disk before any validation.
private const val MAX_RESTORE_ARCHIVE_BYTES = 2L * 1024 * 1024 * 1024

// What the picker offers for one of this app's backups. A backup saved from Telegram or a
// server download can be labelled as plain bytes rather than a zip; the restore opens it either way.
private val BACKUP_PICKER_TYPES = arrayOf("application/zip", "application/octet-stream")

// Runs on IO: the copy of a backup of up to 2 GiB ran on the main thread and froze the app.
// Returns the picked file's own name (the copy is a temp file), null when the picker gives none.
private suspend fun copyArchiveToCache(
    context: android.content.Context,
    sourceUri: android.net.Uri,
    tempFile: File,
): String? = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
    var displayName: String? = null
    val declared = context.contentResolver
        .query(
            sourceUri,
            arrayOf(android.provider.OpenableColumns.SIZE, android.provider.OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null,
        )
        ?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            val nameAt = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
            if (nameAt >= 0 && !cursor.isNull(nameAt)) displayName = cursor.getString(nameAt)
            val sizeAt = cursor.getColumnIndex(android.provider.OpenableColumns.SIZE)
            if (sizeAt >= 0 && !cursor.isNull(sizeAt)) cursor.getLong(sizeAt) else null
        }
    if (declared != null && declared > MAX_RESTORE_ARCHIVE_BYTES) {
        error("Backup archive is too large (${declared.fileSizeToString()}); the limit is 2 GiB.")
    }
    context.contentResolver.openInputStream(sourceUri)?.use { inputStream ->
        FileOutputStream(tempFile).use { outputStream ->
            val buffer = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val read = inputStream.read(buffer)
                if (read < 0) break
                total += read
                if (total > MAX_RESTORE_ARCHIVE_BYTES) {
                    error("Backup archive exceeds the 2 GiB limit; refusing to copy it into the cache.")
                }
                outputStream.write(buffer, 0, read)
            }
        }
    }
    displayName
}

/** How recent the newest backup of any kind is. */
internal enum class BackupFreshness { NEVER, TODAY, RECENT, STALE }

internal fun backupFreshness(lastMs: Long, nowMs: Long, zone: ZoneId, staleDays: Int = 7): BackupFreshness {
    if (lastMs <= 0L) return BackupFreshness.NEVER
    val lastDay = Instant.ofEpochMilli(lastMs).atZone(zone).toLocalDate()
    val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
    return when {
        lastDay == today -> BackupFreshness.TODAY
        nowMs - lastMs > staleDays * 86_400_000L -> BackupFreshness.STALE
        else -> BackupFreshness.RECENT
    }
}

/**
 * Whether the status card shows "backed up": the same rule as Today ([safeBackupHealthy]), from
 * the daily backup alone. A manual export or a cloud upload never makes a stale daily one look fine.
 */
internal fun backupCardGood(dailyOn: Boolean, dailyError: String, dailyLastSuccessMs: Long, nowMs: Long): Boolean =
    safeBackupHealthy(dailyOn, dailyError, dailyLastSuccessMs, nowMs)

/** What made a copy kept on this phone, read from its file name. */
internal enum class PhoneCopyKind { BEFORE_UPDATE, BEFORE_RESTORE, WEEKLY }

internal fun phoneCopyKindOf(name: String): PhoneCopyKind = when {
    name.startsWith(AutoSnapshotPolicy.PRE_UPGRADE_PREFIX) -> PhoneCopyKind.BEFORE_UPDATE
    name.startsWith(AutoSnapshotPolicy.PRE_RESTORE_PREFIX) -> PhoneCopyKind.BEFORE_RESTORE
    else -> PhoneCopyKind.WEEKLY
}

/** What the restore confirm calls the archive: the name of the file he picked, else [fallback] ("This backup"). */
internal fun restoreConfirmName(picked: String?, fallback: String): String = picked?.takeIf { it.isNotBlank() } ?: fallback

/**
 * The Backup page, one column: a status card that answers "am I backed up?", then the
 * automatic backups, the cloud targets, the copies kept on this phone, restore and imports.
 * (It replaced four tabs that stacked three backup systems and two passphrase fields.)
 */
@Composable
fun BackupHome(
    vm: BackupVM,
    contentPadding: PaddingValues,
    onShowRestartDialog: () -> Unit,
    header: (@Composable () -> Unit)? = null,
) {
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val resources = LocalResources.current
    val navController = LocalNavController.current
    val selectedBackupItems by vm.localBackupItems.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val safePassphraseSet by vm.safeBackupPassphraseSet.collectAsStateWithLifecycle()
    val safeRunning by vm.safeBackupRunning.collectAsStateWithLifecycle()
    var isExporting by remember { mutableStateOf(false) }
    var isRestoring by remember { mutableStateOf(false) }
    var showImportConfirmDialog by remember { mutableStateOf(false) }
    var showExportSheet by remember { mutableStateOf(false) }

    // The auto snapshots were write-only before this: nothing in the app
    // could list or restore them. The list refreshes on entry and after every mutation.
    var autoSnapshots by remember { mutableStateOf<List<File>>(emptyList()) }
    var snapshotToRestore by remember { mutableStateOf<File?>(null) }
    var snapshotPreview by remember { mutableStateOf<RestorePreview?>(null) }
    var snapshotToDelete by remember { mutableStateOf<File?>(null) }
    fun refreshSnapshots() {
        autoSnapshots = AutoSnapshotRunner.listSnapshots(
            AutoSnapshotRunner.snapshotDirectory(context.noBackupFilesDir)
        )
    }
    LaunchedEffect(Unit) { refreshSnapshots() }
    // What a completed restore replaced (the chats written since that backup) is kept a week.
    var replacedCopies by remember { mutableStateOf<List<ReplacedCopy>>(emptyList()) }
    LaunchedEffect(Unit) {
        replacedCopies = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { BackupManager.replacedCopies(context) }
    }

    // local = a backup of this app, chatbox / cherry = another app's export
    var importType by remember { mutableStateOf("local") }

    // Optional backup-archive encryption (manual export/restore only).
    var exportPassphrase by remember { mutableStateOf("") }
    var restorePassphrase by remember { mutableStateOf("") }
    // A picked local archive is previewed and confirmed before restoring.
    var pendingLocalRestore by remember { mutableStateOf<File?>(null) }
    var pendingLocalPreview by remember { mutableStateOf<RestorePreview?>(null) }
    // The picked file's own name for the confirm; the archive itself is a temp copy.
    var pendingLocalName by remember { mutableStateOf<String?>(null) }
    // A restore stopped because no copy of the current data could be kept waits here for his
    // "restore anyway"; a temporary archive stays on disk until he answers.
    var noCopyRestore by remember { mutableStateOf<NoCopyRestore?>(null) }

    // Every restore of this app's own archive goes through here. A missing safety copy parks the
    // restore behind a confirm instead of failing it; a temporary archive is deleted once done.
    suspend fun restoreLocal(file: File, passphrase: String?, temporary: Boolean, allowWithoutSafetyCopy: Boolean = false) {
        isRestoring = true
        var parked = false
        try {
            val summary = vm.restoreFromLocalFile(file, passphrase, allowWithoutSafetyCopy).summary()
            toaster.show(resources.getString(R.string.backup_page_restore_success_detail, summary), type = ToastType.Success)
            onShowRestartDialog()
        } catch (e: NoSafetyCopyException) {
            parked = true
            noCopyRestore = NoCopyRestore(file, passphrase, e.reason, temporary)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w(TAG, "restore of ${file.name} failed", e)
            toaster.show(resources.getString(R.string.backup_page_restore_failed, e.message ?: ""), type = ToastType.Error)
        } finally {
            if (temporary && !parked) file.delete()
            isRestoring = false
        }
    }

    val createDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        uri?.let { targetUri ->
            scope.launch {
                isExporting = true
                try {
                    val exportFile = vm.exportToFile(exportPassphrase.takeIf { it.isNotBlank() })
                    // On IO: a large backup copied on the main thread froze the app.
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        context.contentResolver.openOutputStream(targetUri)?.use { outputStream ->
                            FileInputStream(exportFile).use { inputStream -> inputStream.copyTo(outputStream) }
                        }
                        exportFile.delete()
                    }
                    toaster.show(resources.getString(R.string.backup_page_backup_success), type = ToastType.Success)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    android.util.Log.w(TAG, "export failed", e)
                    toaster.show(
                        resources.getString(R.string.backup_page_restore_failed, e.message ?: ""),
                        type = ToastType.Error,
                    )
                }
                isExporting = false
            }
        }
    }

    val openDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        uri?.let { sourceUri ->
            scope.launch {
                isRestoring = true
                try {
                    when (importType) {
                        "local" -> {
                            val tempFile = File(context.cacheDir, "temp_restore_${System.currentTimeMillis()}.zip")
                            val pickedName = copyArchiveToCache(context, sourceUri, tempFile)
                            val preview = try {
                                vm.previewSnapshot(tempFile, restorePassphrase.takeIf { it.isNotBlank() })
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                tempFile.delete()
                                throw e
                            } catch (e: Exception) {
                                // An encrypted archive that could not be opened (wrong or unreadable
                                // passphrase) is never restored without its confirm: the error
                                // shows and nothing is staged.
                                val encrypted = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                    BackupCipher.isEncrypted(tempFile)
                                }
                                if (encrypted) {
                                    tempFile.delete()
                                    throw e
                                }
                                android.util.Log.w(TAG, "preview of ${tempFile.name} failed", e)
                                null
                            }
                            if (preview != null) {
                                // Park the restore behind the confirm dialog; the temp file
                                // is deleted on confirm or dismiss.
                                pendingLocalRestore = tempFile
                                pendingLocalPreview = preview
                                pendingLocalName = pickedName
                            } else {
                                // Reports its own outcome and deletes the temp file once done.
                                restoreLocal(tempFile, restorePassphrase.takeIf { it.isNotBlank() }, temporary = true)
                            }
                        }

                        "chatbox" -> {
                            val tempFile = File(context.cacheDir, "temp_chatbox_${System.currentTimeMillis()}.zip")
                            try {
                                copyArchiveToCache(context, sourceUri, tempFile)
                                vm.restoreFromChatBox(tempFile)
                            } finally {
                                tempFile.delete()
                            }
                        }

                        "cherry" -> {
                            val tempFile = File(context.cacheDir, "temp_cherry_${System.currentTimeMillis()}.zip")
                            try {
                                copyArchiveToCache(context, sourceUri, tempFile)
                                vm.restoreFromCherryStudio(tempFile)
                            } finally {
                                tempFile.delete()
                            }
                        }
                    }
                    if (importType != "local") {
                        toaster.show(resources.getString(R.string.backup_page_restore_success), type = ToastType.Success)
                        onShowRestartDialog()
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    android.util.Log.w(TAG, "import ($importType) failed", e)
                    toaster.show(
                        resources.getString(R.string.backup_page_restore_failed, e.message ?: ""),
                        type = ToastType.Error,
                    )
                }
                isRestoring = false
            }
        }
    }

    // Backup browser: pick an archive and inspect what is inside it instead of
    // restoring it wholesale - individual conversations/assistants can be merged in.
    val browseLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        uri?.let { sourceUri ->
            scope.launch {
                try {
                    val tempFile = File(context.cacheDir, "temp_browse_${System.currentTimeMillis()}.zip")
                    copyArchiveToCache(context, sourceUri, tempFile)
                    // An encrypted archive (the nightly safe backup) is opened first: the browser
                    // saw an empty archive in it.
                    val browsable = try {
                        vm.browsableCopy(tempFile, restorePassphrase.takeIf { it.isNotBlank() })
                    } catch (t: Throwable) {
                        tempFile.delete()
                        throw t
                    }
                    navController.navigate(Screen.BackupBrowser(path = browsable.absolutePath))
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    android.util.Log.w(TAG, "browse copy failed", e)
                    toaster.show(
                        resources.getString(R.string.backup_page_restore_failed, e.message ?: ""),
                        type = ToastType.Error,
                    )
                }
            }
        }
    }

    val safeReady = settings.safeBackupTreeUri.isNotBlank() && safePassphraseSet
    val lastBackupMs = maxOf(settings.backupReminderConfig.lastBackupTime, settings.safeBackupLastSuccessAt)

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(20.dp),
        contentPadding = contentPadding + PaddingValues(top = 8.dp, bottom = 32.dp),
    ) {
        header?.let { content -> item { content() } }

        item {
            BackupStatusCard(
                lastBackupMs = lastBackupMs,
                dailyOn = settings.safeBackupEnabled,
                dailyError = settings.safeBackupLastError,
                dailyLastSuccessMs = settings.safeBackupLastSuccessAt,
                busy = isExporting || safeRunning,
                dailyReady = safeReady,
                onBackUpNow = { if (safeReady) vm.safeBackupNow() else showExportSheet = true },
                onSaveCopy = { showExportSheet = true },
            )
        }

        item {
            AutomaticSection(vm = vm, settings = settings, snapshots = autoSnapshots)
        }

        item {
            CloudSection(
                settings = settings,
                onOpenWebDav = { navController.navigate(Screen.BackupWebDav) },
                onOpenS3 = { navController.navigate(Screen.BackupS3) },
            )
        }

        item {
            SnapshotListSection(
                snapshots = autoSnapshots,
                onRestore = { snapshotToRestore = it },
                onDelete = { snapshotToDelete = it },
                onBrowse = { snapshot -> navController.navigate(Screen.BackupBrowser(path = snapshot.absolutePath)) },
            )
        }

        if (replacedCopies.isNotEmpty()) {
            item {
                ReplacedCopiesSection(
                    copies = replacedCopies,
                    onMerge = { copy ->
                        scope.launch {
                            // His own database as it was: browsed like a set-aside copy, chats picked to merge back.
                            val archive = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                runCatching { CorruptDatabaseQuarantine.salvageArchive(copy.databaseFolder, context.cacheDir) }
                                    .onFailure { android.util.Log.w(TAG, "could not open a replaced database", it) }
                                    .getOrNull()
                            }
                            if (archive == null) {
                                toaster.show(resources.getString(R.string.backup_replaced_open_failed), type = ToastType.Error)
                            } else {
                                navController.navigate(Screen.BackupBrowser(path = archive.absolutePath, salvage = true))
                            }
                        }
                    },
                )
            }
        }

        item {
            AppCardGroup(title = stringResource(R.string.backup_section_restore)) {
                item(
                    onClick = if (!isRestoring) {
                        { showImportConfirmDialog = true }
                    } else null,
                    headlineContent = { Text(stringResource(R.string.backup_page_local_backup_import)) },
                    supportingContent = {
                        Text(
                            stringResource(
                                if (isRestoring && importType == "local") R.string.backup_page_importing
                                else R.string.backup_page_import_desc
                            )
                        )
                    },
                    leadingContent = { BackupRowIcon(HugeIcons.FileImport, busy = isRestoring && importType == "local") },
                )
                item(
                    onClick = if (!isRestoring) {
                        { browseLauncher.launch(BACKUP_PICKER_TYPES) }
                    } else null,
                    headlineContent = { Text(stringResource(R.string.backup_browse_entry)) },
                    supportingContent = { Text(stringResource(R.string.backup_browse_entry_desc)) },
                    leadingContent = { BackupRowIcon(HugeIcons.Search01) },
                )
            }
        }

        item {
            AppCardGroup(title = stringResource(R.string.backup_page_import_from_other_app)) {
                item(
                    onClick = if (!isRestoring) {
                        {
                            importType = "chatbox"
                            openDocumentLauncher.launch(arrayOf("application/zip"))
                        }
                    } else null,
                    headlineContent = { Text(stringResource(R.string.backup_page_import_from_chatbox)) },
                    supportingContent = { Text(stringResource(R.string.backup_page_import_chatbox_desc)) },
                    leadingContent = { BackupRowIcon(HugeIcons.FileImport, busy = isRestoring && importType == "chatbox") },
                )
                item(
                    onClick = if (!isRestoring) {
                        {
                            importType = "cherry"
                            openDocumentLauncher.launch(arrayOf("application/zip"))
                        }
                    } else null,
                    headlineContent = { Text(stringResource(R.string.backup_page_import_from_cherry_studio)) },
                    supportingContent = { Text(stringResource(R.string.backup_page_import_cherry_studio_desc)) },
                    leadingContent = { BackupRowIcon(HugeIcons.FileImport, busy = isRestoring && importType == "cherry") },
                )
            }
        }

        item {
            Text(
                text = stringResource(R.string.safe_backup_device_bound_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
        }
    }

    if (showExportSheet) {
        AppBottomSheet(onDismissRequest = { showExportSheet = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text(stringResource(R.string.backup_save_copy), style = MaterialTheme.typography.titleLarge)
                BackupItemsPicker(
                    entries = WebDavConfig.BackupItem.entries,
                    selected = selectedBackupItems,
                    label = { item ->
                        when (item) {
                            WebDavConfig.BackupItem.DATABASE -> stringResource(R.string.backup_page_chat_records)
                            WebDavConfig.BackupItem.FILES -> stringResource(R.string.backup_page_files)
                            WebDavConfig.BackupItem.WORKSPACE -> stringResource(R.string.backup_page_workspace_files)
                            WebDavConfig.BackupItem.CREDENTIALS -> stringResource(R.string.backup_page_credentials)
                        }
                    },
                    showCredentialsWarning = WebDavConfig.BackupItem.CREDENTIALS in selectedBackupItems,
                    onCheckedChange = { item, checked ->
                        vm.updateLocalBackupItems(if (checked) selectedBackupItems + item else selectedBackupItems - item)
                    },
                )
                Text(
                    text = stringResource(R.string.backup_page_exclusions_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                AppTextField(
                    value = exportPassphrase,
                    onValueChange = { exportPassphrase = it },
                    labelText = stringResource(R.string.backup_page_export_passphrase),
                    supportingText = { Text(stringResource(R.string.backup_page_export_passphrase_desc)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                AppPrimaryButton(
                    onClick = {
                        showExportSheet = false
                        val timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"))
                        createDocumentLauncher.launch("axon_backup_$timestamp.zip")
                    },
                    enabled = !isExporting,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.backup_export_to_file))
                }
            }
        }
    }

    pendingLocalRestore?.let { pendingFile ->
        AlertDialog(
            onDismissRequest = {
                pendingFile.delete()
                pendingLocalRestore = null
                pendingLocalPreview = null
            },
            title = { Text(stringResource(R.string.backup_restore_confirm_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        stringResource(
                            R.string.backup_restore_confirm_body,
                            restoreConfirmName(pendingLocalName, stringResource(R.string.backup_restore_this_backup)),
                        ),
                    )
                    pendingLocalPreview?.let { preview -> RestorePreviewLines(preview) }
                    Text(
                        text = stringResource(R.string.backup_restore_credentials_notice),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                AppDangerButton(
                    onClick = {
                        val file = pendingFile
                        pendingLocalRestore = null
                        pendingLocalPreview = null
                        scope.launch {
                            restoreLocal(file, restorePassphrase.takeIf { it.isNotBlank() }, temporary = true)
                        }
                    },
                ) {
                    Text(stringResource(R.string.confirm))
                }
            },
            dismissButton = {
                AppQuietButton(
                    onClick = {
                        pendingFile.delete()
                        pendingLocalRestore = null
                        pendingLocalPreview = null
                    },
                ) {
                    Text(stringResource(R.string.cancel))
                }
            },
            containerColor = MaterialTheme.appSurfaces.card,
            tonalElevation = 0.dp,
        )
    }

    if (showImportConfirmDialog) {
        AlertDialog(
            onDismissRequest = { showImportConfirmDialog = false },
            title = { Text(stringResource(R.string.backup_page_local_backup_import)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.backup_page_import_overwrite_confirm))
                    // Masked fields keep the live keys - they are merged back
                    // from the current settings during staging; the literal mask never lands.
                    Text(stringResource(R.string.backup_page_import_masked_credentials_note))
                    // Only needed when the picked archive is encrypted.
                    AppTextField(
                        value = restorePassphrase,
                        onValueChange = { restorePassphrase = it },
                        labelText = stringResource(R.string.backup_page_restore_passphrase),
                        supportingText = { Text(stringResource(R.string.backup_page_restore_passphrase_desc)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                AppDangerButton(
                    onClick = {
                        showImportConfirmDialog = false
                        importType = "local"
                        openDocumentLauncher.launch(BACKUP_PICKER_TYPES)
                    }
                ) {
                    Text(stringResource(R.string.confirm))
                }
            },
            dismissButton = {
                AppQuietButton(onClick = { showImportConfirmDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
            containerColor = MaterialTheme.appSurfaces.card,
            tonalElevation = 0.dp,
        )
    }

    snapshotToRestore?.let { snapshot ->
        // UI-0.3 - inspect the archive first so the confirm dialog can show what changes.
        LaunchedEffect(snapshot) {
            snapshotPreview = previewOrNull(vm, snapshot)
        }
        AlertDialog(
            onDismissRequest = { snapshotToRestore = null },
            title = { Text(stringResource(R.string.backup_auto_snapshot_restore)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.backup_auto_snapshot_restore_msg, snapshot.name))
                    snapshotPreview?.let { preview -> RestorePreviewLines(preview) }
                }
            },
            confirmButton = {
                AppDangerButton(
                    onClick = {
                        snapshotToRestore = null
                        scope.launch {
                            // Same staged path as the picker import:
                            // stageRestore is the single choke point (manifest, caps,
                            // integrity, journal) and the restart dialog applies it.
                            restoreLocal(snapshot, passphrase = null, temporary = false)
                            refreshSnapshots()
                        }
                    }
                ) {
                    Text(stringResource(R.string.confirm))
                }
            },
            dismissButton = {
                AppQuietButton(onClick = { snapshotToRestore = null }) {
                    Text(stringResource(R.string.cancel))
                }
            },
            containerColor = MaterialTheme.appSurfaces.card,
            tonalElevation = 0.dp,
        )
    }

    noCopyRestore?.let { parked ->
        AppConfirmDialog(
            show = true,
            title = stringResource(R.string.backup_restore_no_copy_title),
            confirmText = stringResource(R.string.confirm),
            dismissText = stringResource(R.string.cancel),
            onConfirm = {
                noCopyRestore = null
                scope.launch {
                    restoreLocal(parked.file, parked.passphrase, parked.temporary, allowWithoutSafetyCopy = true)
                    refreshSnapshots()
                }
            },
            onDismiss = {
                noCopyRestore = null
                if (parked.temporary) parked.file.delete()
            },
            destructive = true,
            text = { Text(stringResource(R.string.backup_restore_no_copy_body, parked.reason)) },
        )
    }

    snapshotToDelete?.let { snapshot ->
        val deletedMessage = stringResource(R.string.backup_auto_snapshot_deleted)
        val deleteFailedMessage = stringResource(R.string.backup_auto_snapshot_delete_failed)
        AppConfirmDialog(
            show = true,
            title = stringResource(R.string.backup_auto_snapshot_delete),
            confirmText = stringResource(R.string.delete),
            dismissText = stringResource(R.string.cancel),
            onConfirm = {
                snapshotToDelete = null
                if (snapshot.delete()) {
                    AutoSnapshotRunner.sealedStoresDir(snapshot).deleteRecursively()
                    toaster.show(deletedMessage, type = ToastType.Success)
                } else {
                    toaster.show(deleteFailedMessage, type = ToastType.Error)
                }
                refreshSnapshots()
            },
            onDismiss = { snapshotToDelete = null },
            destructive = true,
            text = { Text(phoneCopyTitle(snapshot)) },
        )
    }
}

/** A restore stopped for want of a safety copy, kept so "restore anyway" can run it again. */
private data class NoCopyRestore(val file: File, val passphrase: String?, val reason: String, val temporary: Boolean)

/** The archive's preview for the restore confirm, or null when it cannot be read. */
private suspend fun previewOrNull(vm: BackupVM, snapshot: File, typed: String? = null): RestorePreview? = try {
    vm.previewSnapshot(snapshot, typed)
} catch (e: kotlinx.coroutines.CancellationException) {
    throw e
} catch (e: Exception) {
    android.util.Log.w(TAG, "preview of ${snapshot.name} failed", e)
    null
}

/** The top of the page: when the last backup was, whether the daily one runs, and Back up now. */
@Composable
private fun BackupStatusCard(
    lastBackupMs: Long,
    dailyOn: Boolean,
    dailyError: String,
    dailyLastSuccessMs: Long,
    busy: Boolean,
    dailyReady: Boolean,
    onBackUpNow: () -> Unit,
    onSaveCopy: () -> Unit,
) {
    // NonObservableLocale: the locale must come from the composition, not Locale.getDefault().
    val locale = LocalConfiguration.current.locales[0]
    val zone = ZoneId.systemDefault()
    val now = System.currentTimeMillis()
    val freshness = backupFreshness(lastBackupMs, now, zone)
    val at = Instant.ofEpochMilli(lastBackupMs).atZone(zone)
    val title = when (freshness) {
        BackupFreshness.NEVER -> stringResource(R.string.backup_status_never)
        BackupFreshness.TODAY -> stringResource(
            R.string.backup_status_today,
            at.format(DateTimeFormatter.ofPattern("HH:mm", locale)),
        )
        BackupFreshness.RECENT -> stringResource(
            R.string.backup_status_last,
            at.format(DateTimeFormatter.ofPattern("d MMM, HH:mm", locale)),
        )
        BackupFreshness.STALE -> stringResource(
            R.string.backup_status_stale,
            at.format(DateTimeFormatter.ofPattern("d MMM", locale)),
        )
    }
    val good = backupCardGood(dailyOn, dailyError, dailyLastSuccessMs, now)
    val detail = when {
        dailyError.isNotBlank() -> stringResource(R.string.safe_backup_last_error, dailyError)
        dailyOn && good -> stringResource(R.string.backup_status_daily_on)
        // On, not failing, but no success for three days: the card says how long.
        dailyOn && dailyLastSuccessMs <= 0L -> stringResource(R.string.safe_backup_never)
        dailyOn -> {
            val days = ((now - dailyLastSuccessMs) / 86_400_000L).toInt()
            pluralStringResource(R.plurals.safe_backup_notification_stale, days, days)
        }
        else -> stringResource(R.string.backup_status_daily_off)
    }
    AppCard(
        modifier = Modifier.fillMaxWidth(),
        color = if (good) MaterialTheme.appSurfaces.accentContainer else MaterialTheme.appSurfaces.card,
        contentPadding = PaddingValues(20.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Icon(
                imageVector = if (good) HugeIcons.ShieldCheck else HugeIcons.AlertCircle,
                contentDescription = null,
                tint = if (good) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                modifier = Modifier.size(28.dp),
            )
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(text = title, style = MaterialTheme.typography.titleMedium)
                Text(
                    text = detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (dailyError.isNotBlank() || (dailyOn && !good)) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
        }
        Spacer(Modifier.height(16.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            AppPrimaryButton(onClick = onBackUpNow, enabled = !busy) {
                if (busy) {
                    CircularWavyProgressIndicator(modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(8.dp))
                }
                Text(stringResource(if (busy) R.string.safe_backup_running else R.string.backup_now))
            }
            // With the daily backup set up, Back up now runs it; a file copy stays one tap away.
            if (dailyReady) {
                AppQuietButton(onClick = onSaveCopy) { Text(stringResource(R.string.backup_save_copy)) }
            }
        }
    }
}

/** Shortest passphrase the daily-backup dialog accepts. */
private const val SAFE_BACKUP_MIN_PASSPHRASE = 8

/**
 * The backups that run on their own: the daily encrypted backup (a folder and a passphrase set
 * once, API keys included), the weekly copy kept on this phone, and the reminder.
 */
@Composable
private fun AutomaticSection(vm: BackupVM, settings: Settings, snapshots: List<File>) {
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    val passphraseSet by vm.safeBackupPassphraseSet.collectAsStateWithLifecycle()
    var showPassphraseDialog by remember { mutableStateOf(false) }
    var showPassphraseTest by remember { mutableStateOf(false) }
    val folderUri = settings.safeBackupTreeUri
    val folderName by produceState<String?>(initialValue = null, folderUri) {
        value = if (folderUri.isBlank()) null else vm.safeBackupFolderName(folderUri)
    }
    val folderFailedMessage = stringResource(R.string.safe_backup_folder_failed)
    val passphraseFailedMessage = stringResource(R.string.safe_backup_passphrase_failed)
    val folderLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val flags = android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
            android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        runCatching { context.contentResolver.takePersistableUriPermission(uri, flags) }
            .onFailure {
                android.util.Log.w(TAG, "safe backup folder grant refused", it)
                toaster.show(folderFailedMessage, type = ToastType.Error)
            }
            .onSuccess {
                // The system caps persisted grants; drop the one for the folder this replaces.
                if (folderUri.isNotBlank() && folderUri != uri.toString()) {
                    runCatching { context.contentResolver.releasePersistableUriPermission(folderUri.toUri(), flags) }
                        .onFailure { android.util.Log.w(TAG, "old folder grant not released", it) }
                }
                vm.setSafeBackupFolder(uri.toString())
            }
    }
    val ready = folderUri.isNotBlank() && passphraseSet
    val reminder = settings.backupReminderConfig

    // The weekly copy's health: when the last one was made and when the next is due.
    val newestWeekly = snapshots
        .filter { it.name.startsWith(AutoSnapshotPolicy.FILE_PREFIX) }
        .maxOfOrNull { it.lastModified() } ?: 0L
    val intervalMs = settings.autoSnapshotIntervalDays.coerceAtLeast(1) * 86_400_000L
    val now = System.currentTimeMillis()
    val overdue = settings.autoSnapshotEnabled && newestWeekly > 0L && now >= newestWeekly + intervalMs
    val weeklyHealth = when {
        !settings.autoSnapshotEnabled -> null
        newestWeekly == 0L -> stringResource(R.string.backup_health_none)
        overdue -> stringResource(R.string.backup_health_overdue, backupAgeLabel((now - newestWeekly - intervalMs) / 86_400_000L))
        else -> stringResource(
            R.string.backup_health_line,
            backupAgeLabel((now - newestWeekly) / 86_400_000L),
            backupAgeLabel((newestWeekly + intervalMs - now) / 86_400_000L),
        )
    }
    // The weekly check that the newest copy really restores, once it has run.
    val restoreTest = remember { me.rerere.rikkahub.data.sync.RestoreTest.last(context) }
    val restoreCheck = when {
        restoreTest == null || restoreTest.chats < 0 -> null
        restoreTest.ok -> stringResource(
            R.string.restore_test_passed,
            java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM).format(java.util.Date(restoreTest.atMs)),
            restoreTest.chats,
        )
        else -> stringResource(
            R.string.restore_test_failed_short,
            java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM).format(java.util.Date(restoreTest.atMs)),
            restoreTest.detail.orEmpty(),
        )
    }
    val weeklySubtitle = listOfNotNull(stringResource(R.string.backup_weekly_desc), weeklyHealth, restoreCheck)
        .joinToString("\n")
    val dailyTitle = stringResource(R.string.safe_backup_enable)
    val dailySubtitle = stringResource(if (ready) R.string.backup_daily_ready else R.string.backup_daily_setup)
    val folderTitle = stringResource(R.string.safe_backup_folder)
    val folderValue = if (folderUri.isBlank()) {
        stringResource(R.string.safe_backup_folder_none)
    } else {
        folderName ?: folderUri.toUri().lastPathSegment.orEmpty()
    }
    val passphraseTitle = stringResource(R.string.safe_backup_passphrase)
    val passphraseValue = stringResource(
        if (passphraseSet) R.string.safe_backup_passphrase_set else R.string.safe_backup_passphrase_not_set
    )
    val passphraseTestTitle = stringResource(R.string.safe_backup_passphrase_test)
    // Whether each daily backup also leaves the phone, and what the last try did.
    val offPhoneTitle = stringResource(R.string.offphone_row_title)
    val offPhoneLast = when {
        settings.safeBackupOffPhoneAt > 0L -> stringResource(
            R.string.offphone_row_last,
            android.text.format.DateUtils.getRelativeTimeSpanString(
                settings.safeBackupOffPhoneAt, now, android.text.format.DateUtils.MINUTE_IN_MILLIS,
            ).toString(),
        )
        settings.safeBackupOffPhoneSince > 0L -> stringResource(R.string.offphone_row_never)
        else -> null
    }
    val offPhoneSubtitle = listOfNotNull(
        stringResource(R.string.offphone_row_desc),
        offPhoneLast,
        settings.safeBackupOffPhoneNote.ifBlank { null },
    ).joinToString("\n")
    val offPhoneStale = safeBackupOffPhoneStale(
        settings.safeBackupEnabled, settings.safeBackupOffPhoneAt, settings.safeBackupOffPhoneSince, now,
    )
    val weeklyTitle = stringResource(R.string.backup_auto_snapshot)
    val reminderTitle = stringResource(R.string.backup_reminder_title)
    val reminderSubtitle = pluralStringResource(R.plurals.backup_reminder_desc, reminder.intervalDays, reminder.intervalDays)

    AppCardGroup(title = stringResource(R.string.backup_section_automatic)) {
        row(
            title = dailyTitle,
            subtitle = dailySubtitle,
            icon = HugeIcons.ShieldCheck,
            checked = settings.safeBackupEnabled,
            onCheckedChange = { vm.setSafeBackupEnabled(it) },
            // Turning it off always works; turning it on needs a folder and a passphrase.
            enabled = ready || settings.safeBackupEnabled,
        )
        row(
            title = folderTitle,
            subtitle = folderValue,
            icon = HugeIcons.Folder01,
            onClick = { folderLauncher.launch(null) },
        )
        row(
            title = passphraseTitle,
            subtitle = passphraseValue,
            icon = HugeIcons.Shield01,
            onClick = { showPassphraseDialog = true },
        )
        if (passphraseSet) {
            row(
                title = passphraseTestTitle,
                icon = HugeIcons.Tick02,
                onClick = { showPassphraseTest = true },
            )
        }
        row(
            title = offPhoneTitle,
            subtitle = offPhoneSubtitle,
            icon = HugeIcons.Upload02,
            alert = offPhoneStale,
        )
        row(
            title = weeklyTitle,
            subtitle = weeklySubtitle,
            icon = HugeIcons.Clock01,
            checked = settings.autoSnapshotEnabled,
            onCheckedChange = { enabled ->
                vm.updateSettings { latest -> latest.copy(autoSnapshotEnabled = enabled) }
                // arm/cancel the worker immediately; the launch
                // sweep alone left the toggle inert until the next cold start.
                AutoSnapshotRunner.scheduleNext(
                    context = context,
                    enabled = enabled,
                    lastRunAtEpochMs = settings.autoSnapshotLastRunAt,
                    intervalDays = settings.autoSnapshotIntervalDays,
                )
            },
            alert = overdue,
        )
        row(
            title = reminderTitle,
            subtitle = reminderSubtitle,
            icon = HugeIcons.Notification01,
            checked = reminder.enabled,
            onCheckedChange = { on ->
                vm.updateSettings { latest -> latest.copy(backupReminderConfig = latest.backupReminderConfig.copy(enabled = on)) }
            },
        )
        if (reminder.enabled) {
            item(
                headlineContent = { Text(stringResource(R.string.backup_page_reminder_interval)) },
                supportingContent = {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(1, 3, 7, 14, 30).forEach { days ->
                            AppFilterChip(
                                selected = reminder.intervalDays == days,
                                onClick = {
                                    vm.updateSettings { latest ->
                                        latest.copy(backupReminderConfig = latest.backupReminderConfig.copy(intervalDays = days))
                                    }
                                },
                                label = { Text(pluralStringResource(R.plurals.backup_reminder_days, days, days)) },
                            )
                        }
                    }
                },
            )
        }
    }

    if (showPassphraseTest) {
        val okMessage = stringResource(R.string.safe_backup_passphrase_test_ok)
        val wrongMessage = stringResource(R.string.safe_backup_passphrase_test_wrong)
        val unreadableMessage = stringResource(R.string.safe_backup_check_unreadable)
        SafeBackupPassphraseTestDialog(
            onDismiss = { showPassphraseTest = false },
            onCheck = { candidate ->
                showPassphraseTest = false
                scope.launch {
                    when (vm.checkSafeBackupPassphrase(candidate)) {
                        true -> toaster.show(okMessage, type = ToastType.Success)
                        false -> toaster.show(wrongMessage, type = ToastType.Error)
                        // The saved passphrase cannot be opened right now; nothing was saved or lost.
                        null -> toaster.show(unreadableMessage, type = ToastType.Error)
                    }
                }
            },
        )
    }

    if (showPassphraseDialog) {
        SafeBackupPassphraseDialog(
            onDismiss = { showPassphraseDialog = false },
            onSave = { passphrase ->
                showPassphraseDialog = false
                scope.launch {
                    if (!vm.setSafeBackupPassphrase(passphrase)) {
                        toaster.show(passphraseFailedMessage, type = ToastType.Error)
                    }
                }
            },
        )
    }
}

/** WebDAV and S3 as two rows that open their own screens; each says whether it is set up. */
@Composable
private fun CloudSection(settings: Settings, onOpenWebDav: () -> Unit, onOpenS3: () -> Unit) {
    val notSetUp = stringResource(R.string.backup_cloud_not_set_up)
    val webDavUrl = settings.webDavConfig.url
    val webDavHost = webDavUrl.takeIf { it.isNotBlank() }?.let { url -> url.toUri().host ?: url }
    val s3Bucket = settings.s3Config.bucket.takeIf { settings.s3Config.endpoint.isNotBlank() && it.isNotBlank() }
    val webDavTitle = stringResource(R.string.backup_cloud_webdav)
    val s3Title = stringResource(R.string.backup_cloud_s3)
    AppCardGroup(title = stringResource(R.string.backup_section_cloud)) {
        row(
            title = webDavTitle,
            subtitle = webDavHost,
            status = if (webDavHost == null) notSetUp else null,
            icon = HugeIcons.Database02,
            onClick = onOpenWebDav,
        )
        row(
            title = s3Title,
            subtitle = s3Bucket,
            status = if (s3Bucket == null) notSetUp else null,
            icon = HugeIcons.Database02,
            onClick = onOpenS3,
        )
    }
}

/** A copy's title: why it was made ("Before update", "Weekly copy", "Before restore"). */
@Composable
private fun phoneCopyTitle(file: File): String = stringResource(
    when (phoneCopyKindOf(file.name)) {
        PhoneCopyKind.BEFORE_UPDATE -> R.string.backup_copy_before_update
        PhoneCopyKind.BEFORE_RESTORE -> R.string.backup_copy_before_restore
        PhoneCopyKind.WEEKLY -> R.string.backup_copy_weekly
    }
)

/**
 * The copies kept on this phone (weekly copies and the ones made before an update or a restore),
 * newest first: what made each, when and how big, and a menu to browse, restore or delete it.
 */
@Composable
internal fun SnapshotListSection(
    snapshots: List<File>,
    onRestore: (File) -> Unit,
    onDelete: (File) -> Unit,
    onBrowse: (File) -> Unit,
) {
    // NonObservableLocale: the locale must come from the composition, not Locale.getDefault().
    val locale = LocalConfiguration.current.locales[0]
    val zone = ZoneId.systemDefault()
    val dateFormat = DateTimeFormatter.ofPattern("d MMM, HH:mm", locale)
    val empty = stringResource(R.string.backup_auto_snapshot_empty)
    val titles = snapshots.map { phoneCopyTitle(it) }
    AppCardGroup(title = stringResource(R.string.backup_section_copies)) {
        if (snapshots.isEmpty()) {
            row(title = empty)
        }
        snapshots.forEachIndexed { index, snapshot ->
            item(
                headlineContent = { Text(titles[index], maxLines = 1, overflow = TextOverflow.Ellipsis) },
                supportingContent = {
                    Text(
                        text = Instant.ofEpochMilli(snapshot.lastModified()).atZone(zone).format(dateFormat) +
                            " · " + snapshot.length().fileSizeToString(),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                leadingContent = { AppRowIcon(icon = HugeIcons.Clock01, tint = 2) },
                trailingContent = {
                    PhoneCopyMenu(
                        onBrowse = { onBrowse(snapshot) },
                        onRestore = { onRestore(snapshot) },
                        onDelete = { onDelete(snapshot) },
                    )
                },
            )
        }
    }
}

/** The databases restores replaced, each with "Merge chats from it". */
@Composable
internal fun ReplacedCopiesSection(copies: List<ReplacedCopy>, onMerge: (ReplacedCopy) -> Unit) {
    val locale = LocalConfiguration.current.locales[0]
    val zone = ZoneId.systemDefault()
    val dateFormat = DateTimeFormatter.ofPattern("d MMM, HH:mm", locale)
    AppCardGroup(title = stringResource(R.string.backup_section_replaced)) {
        copies.forEach { copy ->
            item(
                onClick = { onMerge(copy) },
                headlineContent = {
                    Text(
                        stringResource(R.string.backup_replaced_row, Instant.ofEpochMilli(copy.replacedAtMs).atZone(zone).format(dateFormat)),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                supportingContent = { Text(stringResource(R.string.backup_replaced_desc)) },
                leadingContent = { AppRowIcon(icon = HugeIcons.Clock01, tint = 2) },
                trailingContent = { Text(stringResource(R.string.db_set_aside_merge)) },
            )
        }
    }
}

@Composable
private fun PhoneCopyMenu(onBrowse: () -> Unit, onRestore: () -> Unit, onDelete: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }) {
            Icon(HugeIcons.MoreVertical, contentDescription = stringResource(R.string.backup_copy_more))
        }
        AppDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            AppMenuItem(
                text = { Text(stringResource(R.string.backup_snapshot_browse)) },
                onClick = {
                    open = false
                    onBrowse()
                },
            )
            AppMenuItem(
                text = { Text(stringResource(R.string.backup_page_restore_now)) },
                onClick = {
                    open = false
                    onRestore()
                },
            )
            AppMenuItem(
                text = { Text(stringResource(R.string.delete)) },
                onClick = {
                    open = false
                    onDelete()
                },
                destructive = true,
            )
        }
    }
}

/** Type the daily-backup passphrase from memory and hear whether it is the right one. */
/** "Test my passphrase": here and as the monthly check on Today. */
@Composable
internal fun SafeBackupPassphraseTestDialog(onDismiss: () -> Unit, onCheck: (CharArray) -> Unit) {
    var typed by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.safe_backup_passphrase_test)) },
        text = {
            AppTextField(
                value = typed,
                onValueChange = { typed = it },
                labelText = stringResource(R.string.safe_backup_passphrase),
                visualTransformation = PasswordVisualTransformation(),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            AppPrimaryButton(onClick = { onCheck(typed.toCharArray()) }, enabled = typed.isNotEmpty()) {
                Text(stringResource(R.string.confirm))
            }
        },
        dismissButton = {
            AppQuietButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}

@Composable
private fun SafeBackupPassphraseDialog(onDismiss: () -> Unit, onSave: (CharArray) -> Unit) {
    var first by remember { mutableStateOf("") }
    var second by remember { mutableStateOf("") }
    val tooShort = first.length < SAFE_BACKUP_MIN_PASSPHRASE
    val mismatch = second.isNotEmpty() && second != first
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.safe_backup_passphrase_dialog_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.safe_backup_passphrase_warning),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
                AppTextField(
                    value = first,
                    onValueChange = { first = it },
                    labelText = stringResource(R.string.safe_backup_passphrase),
                    supportingText = {
                        if (first.isNotEmpty() && tooShort) {
                            Text(pluralStringResource(R.plurals.safe_backup_passphrase_too_short, SAFE_BACKUP_MIN_PASSPHRASE, SAFE_BACKUP_MIN_PASSPHRASE))
                        }
                    },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                AppTextField(
                    value = second,
                    onValueChange = { second = it },
                    labelText = stringResource(R.string.safe_backup_passphrase_repeat),
                    supportingText = {
                        if (mismatch) Text(stringResource(R.string.safe_backup_passphrase_mismatch))
                    },
                    isError = mismatch,
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            AppPrimaryButton(
                onClick = { onSave(first.toCharArray()) },
                enabled = !tooShort && second == first,
            ) {
                Text(stringResource(R.string.confirm))
            }
        },
        dismissButton = {
            AppQuietButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        },
        containerColor = MaterialTheme.appSurfaces.card,
        tonalElevation = 0.dp,
    )
}

/** UI-0.3 - what the archive contains vs what is new on this device, shown pre-restore. */
@Composable
private fun RestorePreviewLines(p: RestorePreview) {
    // NonObservableLocale: the locale must come from the composition, not Locale.getDefault().
    val locale = LocalConfiguration.current.locales[0]
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = stringResource(R.string.backup_restore_preview_title),
            style = MaterialTheme.typography.labelLarge,
        )
        Text(
            text = stringResource(
                R.string.backup_restore_preview_conversations,
                p.conversationsTotal,
                p.conversationsNew,
            ),
            style = MaterialTheme.typography.bodySmall,
        )
        Text(
            text = stringResource(
                R.string.backup_restore_preview_assistants,
                p.assistantsTotal,
                p.assistantsNew,
            ),
            style = MaterialTheme.typography.bodySmall,
        )
        Text(
            text = stringResource(
                R.string.backup_restore_preview_created,
                java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", locale)
                    .format(java.util.Date(p.createdAtEpochMs)),
            ),
            style = MaterialTheme.typography.bodySmall,
        )
        if (!p.hasDatabase) {
            Text(
                text = stringResource(R.string.backup_restore_preview_no_database),
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

/** Localized "today" / "Nd" age label for the weekly copy's health line. */
@Composable
private fun backupAgeLabel(days: Long): String =
    if (days <= 0) stringResource(R.string.backup_age_today)
    else stringResource(R.string.backup_age_days, days)

/** A backup row's icon, or a spinner in the same slot while that row's job runs. */
@Composable
private fun BackupRowIcon(icon: ImageVector, busy: Boolean = false) {
    if (busy) {
        Box(modifier = Modifier.size(AppRowIconSize), contentAlignment = Alignment.Center) {
            CircularWavyProgressIndicator(modifier = Modifier.size(24.dp))
        }
    } else {
        AppRowIcon(icon = icon, tint = 2)
    }
}
