package me.rerere.rikkahub.ui.pages.setting.storage

import android.content.Context
import android.os.StatFs
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.context.LocalSettings
import com.dokar.sonner.ToastType
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.ui.components.ui.AppDangerButton
import me.rerere.rikkahub.ui.components.ui.AppPage
import me.rerere.rikkahub.ui.components.ui.AppConfirmDialog
import me.rerere.rikkahub.ui.components.ui.AppSecondaryButton
import me.rerere.rikkahub.utils.plus

/** On-device storage breakdown with the safe cleanups. */
internal data class StorageStats(
    val databaseBytes: Long = 0,
    val mediaBytes: Long = 0,
    val filesBytes: Long = 0,
    val workspaceBytes: Long = 0,
    /** The on-device models, llama.cpp's and LiteRT's (filesDir/local-models), and llama.cpp's saved
     *  prompt starts (filesDir/llama-prompt-starts). */
    val localModelsBytes: Long = 0,
    val cacheBytes: Long = 0,
    val freeBytes: Long = 0,
) {
    val usedBytes: Long get() = databaseBytes + mediaBytes + filesBytes + workspaceBytes + localModelsBytes
}

/** Bounded recursive size (50k entries; never follows symlinks). */
internal fun directorySizeBytes(dir: File, maxEntries: Int = 50_000): Long {
    if (!dir.isDirectory) return 0L
    var total = 0L
    var seen = 0
    val queue = ArrayDeque<File>()
    queue.add(dir)
    while (queue.isNotEmpty() && seen < maxEntries) {
        val current = queue.removeFirst()
        val children = current.listFiles() ?: continue
        for (child in children) {
            if (seen++ >= maxEntries) break
            if (runCatching { java.nio.file.Files.isSymbolicLink(child.toPath()) }.getOrDefault(false)) continue
            if (child.isDirectory) queue.add(child) else total += child.length()
        }
    }
    return total
}

internal fun computeStorageStats(context: Context): StorageStats {
    val dbDir = context.getDatabasePath("x").parentFile
    val databaseBytes = (dbDir?.listFiles() ?: emptyArray())
        .filter { it.isFile }
        .sumOf { it.length() }
    val media = directorySizeBytes(File(context.filesDir, FileFolders.IMAGES)) +
        directorySizeBytes(File(context.filesDir, FileFolders.VIDEOS))
    val files = listOf(FileFolders.UPLOAD, FileFolders.SKILLS, FileFolders.FONTS)
        .sumOf { directorySizeBytes(File(context.filesDir, it)) }
    val workspaces = directorySizeBytes(File(context.filesDir, FileFolders.WORKSPACES))
    // Both runtimes install under one folder, a subfolder each (ModelInstall.targetFile); llama.cpp
    // keeps its saved prompt starts beside it.
    val localModels = directorySizeBytes(File(context.filesDir, me.rerere.locallm.ModelInstall.LOCAL_MODELS_DIRNAME)) +
        directorySizeBytes(me.rerere.llamacpp.PromptStarts.folderIn(context.filesDir))
    val cache = directorySizeBytes(context.cacheDir)
    val free = runCatching { StatFs(context.filesDir.path).availableBytes }.getOrDefault(0L)
    return StorageStats(
        databaseBytes = databaseBytes,
        mediaBytes = media,
        filesBytes = files,
        workspaceBytes = workspaces,
        localModelsBytes = localModels,
        cacheBytes = cache,
        freeBytes = free,
    )
}

internal fun formatStorageBytes(bytes: Long): String {
    val kb = bytes / 1024.0
    val mb = kb / 1024.0
    val gb = mb / 1024.0
    return when {
        gb >= 1 -> String.format(java.util.Locale.US, "%.1f GB", gb)
        mb >= 1 -> String.format(java.util.Locale.US, "%.1f MB", mb)
        else -> String.format(java.util.Locale.US, "%.0f KB", kb)
    }
}

@Composable
fun StoragePage() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val toaster = LocalToaster.current
    var stats by remember { mutableStateOf<StorageStats?>(null) }
    var confirmCache by remember { mutableStateOf(false) }
    var confirmMedia by remember { mutableStateOf(false) }
    var refreshTick by remember { mutableIntStateOf(0) }

    LaunchedEffect(refreshTick) {
        stats = withContext(Dispatchers.IO) { computeStorageStats(context) }
    }

    fun refresh() { refreshTick += 1 }

    AppConfirmDialog(
        show = confirmCache,
        title = stringResource(R.string.storage_clear_cache),
        confirmText = stringResource(R.string.delete),
        dismissText = stringResource(R.string.cancel),
        onConfirm = {
            confirmCache = false
            scope.launch {
                withContext(Dispatchers.IO) {
                    context.cacheDir.listFiles()?.forEach { it.deleteRecursively() }
                }
                refresh()
            }
        },
        onDismiss = { confirmCache = false },
        destructive = true,
        text = { Text(stringResource(R.string.storage_clear_cache_body)) },
    )
    AppConfirmDialog(
        show = confirmMedia,
        title = stringResource(R.string.storage_clear_media),
        confirmText = stringResource(R.string.delete),
        dismissText = stringResource(R.string.cancel),
        onConfirm = {
            confirmMedia = false
            scope.launch {
                val deleted = withContext(Dispatchers.IO) {
                    var n = 0
                    listOf(FileFolders.IMAGES, FileFolders.VIDEOS).forEach { folder ->
                        File(context.filesDir, folder).listFiles()?.forEach { f ->
                            if (f.isFile && f.delete()) n++
                        }
                    }
                    n
                }
                // Plurals, resolved through the application context so the
                // read is fresh at post time and not a LocalContext value read
                // (lint LocalContextResourcesRead).
                val appResources = context.applicationContext.resources
                toaster.show(
                    appResources.getQuantityString(R.plurals.storage_media_deleted, deleted, deleted),
                    type = ToastType.Success,
                )
                refresh()
            }
        },
        onDismiss = { confirmMedia = false },
        destructive = true,
        text = { Text(stringResource(R.string.storage_clear_media_body)) },
    )

    val lastSafeBackupBytes = LocalSettings.current.safeBackupLastBytes
    AppPage(title = stringResource(R.string.setting_page_storage)) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = padding + PaddingValues(vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            val current = stats
            if (current == null) {
                item { Text(stringResource(R.string.calculating)) }
            } else {
                item { StorageRow(stringResource(R.string.storage_total), current.usedBytes) }
                item { StorageRow(stringResource(R.string.storage_database), current.databaseBytes) }
                item { StorageRow(stringResource(R.string.storage_media), current.mediaBytes) }
                item { StorageRow(stringResource(R.string.storage_files), current.filesBytes) }
                item { StorageRow(stringResource(R.string.storage_workspaces), current.workspaceBytes) }
                item { StorageRow(stringResource(R.string.storage_local_models), current.localModelsBytes) }
                item { StorageRow(stringResource(R.string.storage_cache), current.cacheBytes) }
                // The safe backup lives in a folder the owner picked, outside app storage.
                if (lastSafeBackupBytes > 0L) {
                    item { StorageRow(stringResource(R.string.storage_last_safe_backup), lastSafeBackupBytes) }
                }
                item {
                    Text(
                        text = stringResource(R.string.storage_free, formatStorageBytes(current.freeBytes)),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    AppSecondaryButton(
                        onClick = { confirmCache = true },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.storage_clear_cache)) }
                    AppDangerButton(
                        onClick = { confirmMedia = true },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.storage_clear_media)) }
                }
            }
            item {
                Text(
                    text = stringResource(R.string.storage_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun StorageRow(label: String, bytes: Long) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium)
        Text(formatStorageBytes(bytes), style = MaterialTheme.typography.bodyMedium)
    }
}
