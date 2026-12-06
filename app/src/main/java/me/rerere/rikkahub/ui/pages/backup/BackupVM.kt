package me.rerere.rikkahub.ui.pages.backup

import android.app.Application
import android.util.Log
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.WebDavConfig
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.files.saveUploadFromBytes
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.sync.AutoSnapshotPolicy
import me.rerere.rikkahub.data.sync.AutoSnapshotRunner
import me.rerere.rikkahub.data.sync.BackupCipher
import me.rerere.rikkahub.data.sync.importer.ChatboxImporter
import me.rerere.rikkahub.data.sync.importer.CherryStudioProviderImporter
import me.rerere.rikkahub.data.sync.webdav.WebDavBackupItem
import me.rerere.rikkahub.data.sync.webdav.WebDavSync
import me.rerere.rikkahub.data.sync.S3BackupItem
import me.rerere.rikkahub.data.sync.S3Sync
import me.rerere.rikkahub.data.sync.BackupBrowser
import me.rerere.rikkahub.data.sync.RestoreContents
import me.rerere.rikkahub.data.sync.RestorePreview
import me.rerere.rikkahub.data.sync.previewOf
import me.rerere.rikkahub.data.sync.SafeBackupPassphraseStore
import me.rerere.rikkahub.service.SafeBackupWorker
import me.rerere.rikkahub.utils.UiState
import java.io.File

private const val TAG = "BackupVM"

/** The safe-backup run queued after the passphrase changes (see BackupVM.setSafeBackupPassphrase). */
private const val SAFE_BACKUP_NEW_PASSPHRASE_WORK = "safe_backup_new_passphrase"

/**
 * Security round - the local-export checklist starts from every item EXCEPT credentials.
 * A plaintext secrets.json appears in the exported zip only when the user explicitly
 * checks the Credentials row (the item's own KDoc says it is off by default; the UI
 * default previously disagreed by starting from the full entries list). Remote-sync
 * defaults were already credential-free.
 */
internal fun defaultLocalExportItems(): List<WebDavConfig.BackupItem> =
    WebDavConfig.BackupItem.entries.filter { it != WebDavConfig.BackupItem.CREDENTIALS }

class BackupVM(
    private val settingsStore: SettingsStore,
    private val webDavSync: WebDavSync,
    private val s3Sync: S3Sync,
    private val conversationRepository: ConversationRepository,
    private val filesManager: FilesManager,
    private val backupBrowser: BackupBrowser,
    private val context: Application,
    private val safeBackupPassphrase: SafeBackupPassphraseStore,
) : ViewModel() {
    val settings = settingsStore.settingsFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = Settings.dummy()
    )

    val webDavBackupItems = MutableStateFlow<UiState<List<WebDavBackupItem>>>(UiState.Idle)
    val s3BackupItems = MutableStateFlow<UiState<List<S3BackupItem>>>(UiState.Idle)
    val localBackupItems = MutableStateFlow(defaultLocalExportItems())

    init {
        loadBackupFileItems()
        loadS3BackupFileItems()
    }

    // Daily safe backup (see SafeBackupRunner).
    val safeBackupPassphraseSet = MutableStateFlow(safeBackupPassphrase.isSet())

    /** A "Back up now" run is queued or running. */
    val safeBackupRunning = androidx.work.WorkManager.getInstance(context)
        .getWorkInfosForUniqueWorkFlow(SafeBackupWorker.WORK_NAME_NOW)
        .map { infos -> infos.any { !it.state.isFinished } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    fun setSafeBackupFolder(uri: String) {
        viewModelScope.launch {
            settingsStore.update { it.copy(safeBackupTreeUri = uri, safeBackupLastError = "") }
        }
    }

    suspend fun safeBackupFolderName(uri: String): String? = withContext(Dispatchers.IO) {
        runCatching { DocumentFile.fromTreeUri(context, uri.toUri())?.name }
            .onFailure { Log.w(TAG, "safe backup folder name unreadable", it) }
            .getOrNull()
    }

    /** Whether [candidate] is the safe-backup passphrase; null when it cannot be read now. */
    suspend fun checkSafeBackupPassphrase(candidate: CharArray): Boolean? = withContext(Dispatchers.IO) {
        try {
            safeBackupPassphrase.matches(candidate)
        } finally {
            candidate.fill('\u0000')
        }
    }

    /**
     * Seals the passphrase on this phone; false when the keystore refused. With the daily backup
     * on, one ordinary run is queued at once: copies already in the folder keep the passphrase they
     * were made with, so until a copy under the new one exists, only the old one opens his backups.
     */
    suspend fun setSafeBackupPassphrase(passphrase: CharArray): Boolean = withContext(Dispatchers.IO) {
        try {
            safeBackupPassphrase.write(passphrase)
            safeBackupPassphraseSet.value = true
            if (settings.value.safeBackupEnabled) queueSafeBackupUnderNewPassphrase()
            true
        } catch (e: Exception) {
            Log.e(TAG, "could not store the safe backup passphrase", e)
            false
        } finally {
            passphrase.fill('\u0000')
        }
    }

    fun setSafeBackupEnabled(enabled: Boolean) {
        viewModelScope.launch {
            settingsStore.update { it.copy(safeBackupEnabled = enabled) }
            if (enabled) SafeBackupWorker.schedule(context) else SafeBackupWorker.cancel(context)
        }
    }

    fun safeBackupNow() = SafeBackupWorker.enqueueNow(context)

    /**
     * One ordinary daily-backup run, now and without the charger: not "Back up now", so the
     * shrink guard still keeps the older copies if this one comes out much smaller. Queued after
     * a run already going, which may have read the old passphrase.
     */
    private fun queueSafeBackupUnderNewPassphrase() {
        val request = androidx.work.OneTimeWorkRequestBuilder<SafeBackupWorker>()
            .setInputData(androidx.work.workDataOf(SafeBackupWorker.KEY_FORCE to true))
            .build()
        androidx.work.WorkManager.getInstance(context).enqueueUniqueWork(
            SAFE_BACKUP_NEW_PASSPHRASE_WORK,
            androidx.work.ExistingWorkPolicy.APPEND_OR_REPLACE,
            request,
        )
    }

    fun updateSettings(settings: Settings) {
        viewModelScope.launch {
            settingsStore.update(settings)
        }
    }

    /** Applies [transform] to the latest settings, so a change made meanwhile is never reverted. */
    fun updateSettings(transform: (Settings) -> Settings) {
        viewModelScope.launch {
            settingsStore.update(transform)
        }
    }

    fun updateLocalBackupItems(items: List<WebDavConfig.BackupItem>) {
        localBackupItems.value = items
    }

    fun loadBackupFileItems() {
        viewModelScope.launch {
            runCatching {
                webDavBackupItems.emit(UiState.Loading)
                webDavBackupItems.emit(
                    value = UiState.Success(
                        data = webDavSync.listBackupFiles(
                            config = settings.value.webDavConfig
                        ).sortedByDescending { it.lastModified }
                    )
                )
            }.onFailure {
                webDavBackupItems.emit(UiState.Error(it))
            }
        }
    }

    suspend fun testWebDav() {
        webDavSync.testConnection(settings.value.webDavConfig)
    }

    suspend fun backup() {
        webDavSync.backup(settings.value.webDavConfig)
        recordBackupTime()
    }

    suspend fun restore(item: WebDavBackupItem): RestoreContents =
        webDavSync.restore(config = settings.value.webDavConfig, item = item)

    suspend fun deleteWebDavBackupFile(item: WebDavBackupItem) {
        webDavSync.deleteBackupFile(settings.value.webDavConfig, item)
    }

    suspend fun exportToFile(passphrase: String? = null): File {
        val file = webDavSync.prepareLocalExportFile(
            settings.value.webDavConfig.copy(items = localBackupItems.value),
            passphrase,
        )
        encryptBackupIfAsked(file, passphrase)
        recordBackupTime()
        return file
    }

    suspend fun restoreFromLocalFile(
        file: File,
        passphrase: String? = null,
        allowWithoutSafetyCopy: Boolean = false,
    ): RestoreContents = withContext(Dispatchers.IO) {
        // On IO: an encrypted archive with nothing typed reads the sealed passphrase (a Keystore call).
        withReadableArchive(file, passphrase, safeBackupPassphrase::read) { source ->
            webDavSync.restoreFromLocalFile(
                source,
                settings.value.webDavConfig.copy(items = localBackupItems.value),
                allowWithoutSafetyCopy = allowWithoutSafetyCopy,
                sealedStores = preRestoreSealedStores(file),
            )
        }
    }

    /**
     * UI-0.3 - inspects an archive (local snapshot or picked file) and returns the
     * preview counts shown in the restore-confirm dialog before anything is staged. An
     * encrypted one (the nightly safe backup) is read through [withReadableArchive].
     */
    suspend fun previewSnapshot(file: File, typed: String? = null): RestorePreview =
        withContext(Dispatchers.IO) {
            withReadableArchive(file, typed, safeBackupPassphrase::read) { previewOf(backupBrowser.inspect(it)) }
        }

    /**
     * The picked [file] as the backup browser can open it: a plain archive as it is, an
     * encrypted one decrypted to a `temp_browse_` copy (the browser deletes those on exit) with
     * the encrypted [file] removed.
     */
    suspend fun browsableCopy(file: File, typed: String?): File = withContext(Dispatchers.IO) {
        if (!BackupCipher.isEncrypted(file)) return@withContext file
        val plain = File.createTempFile("temp_browse_", ".zip", file.parentFile)
        try {
            withReadableArchive(file, typed, safeBackupPassphrase::read) { it.copyTo(plain, overwrite = true) }
        } catch (t: Throwable) {
            plain.delete()
            throw t
        }
        file.delete()
        plain
    }

    suspend fun restoreFromChatBox(file: File): ChatboxRestoreResult = withContext(Dispatchers.IO) {
        val currentSettings = settings.value
        var importedConversations = 0
        var skippedExistingConversations = 0
        val result = ChatboxImporter.importStreaming(
            file = file,
            assistantId = currentSettings.assistantId,
            providers = currentSettings.providers,
            shouldImportConversation = { conversationId ->
                val exists = conversationRepository.existsConversationById(conversationId)
                if (exists) skippedExistingConversations++
                !exists
            },
            saveImage = { resource ->
                val entity = filesManager.saveUploadFromBytes(
                    bytes = resource.bytes,
                    displayName = resource.fileName,
                    mimeType = resource.mimeType,
                )
                filesManager.getFile(entity).toUri().toString()
            },
            onConversation = { conversation ->
                conversationRepository.insertConversation(conversation)
                importedConversations++
            }
        )

        val targetAssistantId = currentSettings.assistantId
        settingsStore.update { latestSettings ->
            latestSettings.copy(
                providers = result.providers + latestSettings.providers.filterNot { existing ->
                    result.providers.any { imported -> imported.id == existing.id }
                },
                assistants = latestSettings.assistants.map { assistant ->
                    if (result.hasConversationSystemPrompt && assistant.id == targetAssistantId) {
                        assistant.copy(allowConversationSystemPrompt = true)
                    } else {
                        assistant
                    }
                }
            )
        }

        Log.i(
            TAG,
            "restoreFromChatBox: import ${result.providers.size} providers, " +
                "$importedConversations conversations, skip $skippedExistingConversations existing, " +
                "import ${result.importedImageParts} images, drop ${result.skippedImageParts} images, " +
                "skip ${result.skippedForkMessages} fork messages and ${result.skippedSessions} sessions"
        )
        ChatboxRestoreResult(
            importedProviders = result.providers.size,
            importedConversations = importedConversations,
            skippedExistingConversations = skippedExistingConversations,
            importedImageParts = result.importedImageParts,
            skippedImageParts = result.skippedImageParts,
            skippedEmptyMessages = result.skippedEmptyMessages,
            skippedForkMessages = result.skippedForkMessages,
            skippedSessions = result.skippedSessions,
        )
    }

    suspend fun restoreFromCherryStudio(file: File) {
        // The archive is read on IO; it was parsed on the main thread.
        val importProviders = withContext(Dispatchers.IO) { CherryStudioProviderImporter.importProviders(file) }

        if (importProviders.isEmpty()) {
            throw IllegalArgumentException("No importable providers found in Cherry Studio backup")
        }

        // Don't duplicate providers that are already configured: the old
        // import appended unconditionally, so re-importing the same Cherry backup stacked
        // a second copy of every provider (and its keys).
        val live = settings.value.providers
        val fresh = importProviders.filter { candidate ->
            live.none { it::class == candidate::class && it.name == candidate.name }
        }

        // Names only: a provider's toString carries its API key.
        Log.i(TAG, "restoreFromCherryStudio: import ${fresh.size}/${importProviders.size} providers: ${fresh.map { it.name }}")

        updateSettings(
            settings.value.copy(
                providers = fresh + settings.value.providers,
            )
        )
    }

    // S3 Backup methods
    fun loadS3BackupFileItems() {
        viewModelScope.launch {
            runCatching {
                s3BackupItems.emit(UiState.Loading)
                s3BackupItems.emit(
                    value = UiState.Success(
                        data = s3Sync.listBackupFiles(
                            config = settings.value.s3Config
                        )
                    )
                )
            }.onFailure {
                s3BackupItems.emit(UiState.Error(it))
            }
        }
    }

    suspend fun testS3() {
        s3Sync.testS3(settings.value.s3Config)
    }

    suspend fun backupToS3() {
        s3Sync.backupToS3(settings.value.s3Config)
        recordBackupTime()
    }

    suspend fun restoreFromS3(item: S3BackupItem): RestoreContents =
        s3Sync.restoreFromS3(config = settings.value.s3Config, item = item)

    suspend fun deleteS3BackupFile(item: S3BackupItem) {
        s3Sync.deleteS3BackupFile(settings.value.s3Config, item)
    }

    private suspend fun recordBackupTime() {
        settingsStore.update { settings ->
            settings.copy(
                backupReminderConfig = settings.backupReminderConfig.copy(
                    lastBackupTime = System.currentTimeMillis()
                )
            )
        }
    }
}

data class ChatboxRestoreResult(
    val importedProviders: Int,
    val importedConversations: Int,
    val skippedExistingConversations: Int,
    val importedImageParts: Int,
    val skippedImageParts: Int,
    val skippedEmptyMessages: Int,
    val skippedForkMessages: Int,
    val skippedSessions: Int,
)

/** The sealed stores kept beside a pre-restore copy, or null for any other archive or a copy without them. */
internal fun preRestoreSealedStores(file: File): File? =
    AutoSnapshotRunner.sealedStoresDir(file)
        .takeIf { file.name.startsWith(AutoSnapshotPolicy.PRE_RESTORE_PREFIX) && it.isDirectory }

/** Opt-in whole-file encryption for a manual export: only when a passphrase was given. */
internal suspend fun encryptBackupIfAsked(file: File, passphrase: String?) {
    if (!passphrase.isNullOrBlank()) {
        withContext(Dispatchers.IO) { BackupCipher.encrypt(file, passphrase.toCharArray()) }
    }
}

/**
 * [withDecryptedBackup] with the passphrase he typed, or else the safe-backup one sealed on this
 * phone ([stored], read only for an encrypted archive and wiped after use): the nightly safe
 * backup is always encrypted with it.
 */
internal suspend fun <T> withReadableArchive(
    file: File,
    typed: String?,
    stored: () -> CharArray?,
    block: suspend (File) -> T,
): T {
    typed?.takeIf { it.isNotBlank() }?.let { return withDecryptedBackup(file, it, block) }
    val saved = if (BackupCipher.isEncrypted(file)) stored()?.let { c -> String(c).also { c.fill('\u0000') } } else null
    return try {
        withDecryptedBackup(file, saved, block)
    } catch (e: WrongPassphraseException) {
        // Nothing was typed: the passphrase saved on this phone is what did not fit.
        throw IllegalStateException(STORED_PASSPHRASE_FAILED, e)
    }
}

/** He typed nothing and the safe-backup passphrase saved on this phone did not open the archive. */
internal const val STORED_PASSPHRASE_FAILED =
    "This backup could not be opened with the passphrase saved on this phone. Type its passphrase and try again."

/** The archive did not open with the passphrase given, or it is damaged. */
internal class WrongPassphraseException : IllegalStateException("Wrong passphrase or corrupted archive")

/**
 * Hands [restore] a plain archive. An encrypted one is decrypted to a sibling temp first and the
 * temp is removed afterwards; a plain zip is passed through untouched.
 */
internal suspend fun <T> withDecryptedBackup(file: File, passphrase: String?, restore: suspend (File) -> T): T {
    val source = if (BackupCipher.isEncrypted(file)) {
        val pass = passphrase?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("This backup is encrypted - enter its passphrase first")
        withContext(Dispatchers.IO) {
            val plain = File(file.parentFile ?: file, "decrypted_${System.currentTimeMillis()}.zip")
            try {
                BackupCipher.decrypt(file, plain, pass.toCharArray())
                plain
            } catch (e: javax.crypto.AEADBadTagException) {
                plain.delete()
                throw WrongPassphraseException()
            } catch (t: Throwable) {
                plain.delete()
                throw t
            }
        }
    } else {
        file
    }
    try {
        return restore(source)
    } finally {
        if (source !== file) source.delete()
    }
}
