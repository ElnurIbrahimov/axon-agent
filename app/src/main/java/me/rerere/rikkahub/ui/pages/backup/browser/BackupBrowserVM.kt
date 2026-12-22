package me.rerere.rikkahub.ui.pages.backup.browser

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.sync.BackupBrowser
import me.rerere.rikkahub.utils.UiState
import java.io.File

private const val TAG = "BackupBrowserVM"

data class BrowserImportResult(
    val conversationsImported: Int,
    val conversationsSkipped: Int,
    val conversationsFailed: Int,
    val assistantsImported: Int,
)

/** What the browser page reads from an archive and merges out of it; [AppBrowserSource] is the app's. */
internal interface BrowserSource {
    suspend fun inspect(archive: File, trustedCopy: Boolean): BackupBrowser.ArchiveInfo

    suspend fun merge(
        archive: File,
        conversationIds: Set<String>,
        assistantIds: Set<String>,
        trustedCopy: Boolean,
        setAsideFolder: String,
    ): BrowserImportResult
}

internal class AppBrowserSource(private val browser: BackupBrowser) : BrowserSource {
    override suspend fun inspect(archive: File, trustedCopy: Boolean): BackupBrowser.ArchiveInfo =
        browser.inspect(archive, trustedCopy = trustedCopy)

    override suspend fun merge(
        archive: File,
        conversationIds: Set<String>,
        assistantIds: Set<String>,
        trustedCopy: Boolean,
        setAsideFolder: String,
    ): BrowserImportResult {
        // First: a chat whose assistant is not here is moved to the current one.
        val assistants = browser.importAssistants(archive, assistantIds)
        val conversations = browser.importConversations(
            archive,
            conversationIds,
            trustedCopy = trustedCopy,
            setAsideFolder = setAsideFolder,
        )
        return BrowserImportResult(
            conversationsImported = conversations.imported,
            conversationsSkipped = conversations.skipped,
            conversationsFailed = conversations.failed,
            assistantsImported = assistants,
        )
    }
}

class BackupBrowserVM internal constructor(
    private val path: String,
    /** The archive is his own set-aside damaged database: read as far as it reads, not refused. */
    private val salvage: Boolean = false,
    /** The set-aside folder being salvaged; a merge from it ends only that folder's notice. */
    private val setAsideFolder: String = "",
    private val source: BrowserSource,
) : ViewModel() {

    constructor(
        path: String,
        salvage: Boolean = false,
        setAsideFolder: String = "",
        browser: BackupBrowser,
    ) : this(path, salvage, setAsideFolder, AppBrowserSource(browser))

    private val archive = File(path)

    val state = MutableStateFlow<UiState<BackupBrowser.ArchiveInfo>>(UiState.Loading)
    val selectedConversations = MutableStateFlow<Set<String>>(emptySet())
    val selectedAssistants = MutableStateFlow<Set<String>>(emptySet())
    val importing = MutableStateFlow(false)
    val result = MutableStateFlow<BrowserImportResult?>(null)

    /** True while a merge is still finishing: this page's, or one that a page closed mid-merge left running. */
    val mergeFinishing: StateFlow<Boolean> = mergeRunning.asStateFlow()

    /** The page is gone; a merge still running deletes the browse copy itself when it ends. */
    private var cleared = false

    init {
        load()
    }

    fun load() {
        viewModelScope.launch {
            state.value = UiState.Loading
            runCatching {
                if (!archive.isFile) error("The backup file is no longer available")
                source.inspect(archive, trustedCopy = salvage)
            }.onSuccess {
                state.value = UiState.Success(it)
            }.onFailure {
                state.value = UiState.Error(it)
            }
        }
    }

    fun toggleConversation(id: String) {
        selectedConversations.update { if (id in it) it - id else it + id }
    }

    fun toggleAssistant(id: String) {
        selectedAssistants.update { if (id in it) it - id else it + id }
    }

    fun selectAllConversations() {
        val current = state.value
        if (current is UiState.Success) {
            selectedConversations.value = current.data.conversations
                .filterNot { it.exists }
                .map { it.id }
                .toSet()
        }
    }

    fun clearSelection() {
        selectedConversations.value = emptySet()
        selectedAssistants.value = emptySet()
    }

    fun dismissResult() {
        result.value = null
    }

    fun importSelected() {
        if (importing.value) return
        viewModelScope.launch {
            importing.value = true
            val conversationIds = selectedConversations.value
            val assistantIds = selectedAssistants.value
            try {
                // Leaving the page cancels this scope. A merge cut off there kept the chat it had
                // just written but not its files, and that chat, now already here, was skipped by
                // every later merge. So a merge that has started runs to its end, page or no page.
                val outcome = withContext(NonCancellable) { mergeInTurn(conversationIds, assistantIds) }
                outcome.onSuccess {
                    result.value = it
                    selectedConversations.value = emptySet()
                    selectedAssistants.value = emptySet()
                    load()
                }.onFailure {
                    state.value = UiState.Error(it)
                }
            } finally {
                importing.value = false
                if (cleared) deleteBrowseCopy()
            }
        }
    }

    /**
     * One merge at a time, across pages: a page opened while an earlier merge is still finishing
     * waits for it, so two merges never write the same chat at once.
     */
    private suspend fun mergeInTurn(
        conversationIds: Set<String>,
        assistantIds: Set<String>,
    ): Result<BrowserImportResult> = mergeLock.withLock {
        mergeRunning.value = true
        try {
            Result.success(
                source.merge(archive, conversationIds, assistantIds, trustedCopy = salvage, setAsideFolder = setAsideFolder)
            )
        } catch (e: Exception) {
            Log.w(TAG, "The merge failed", e)
            Result.failure<BrowserImportResult>(e)
        } finally {
            mergeRunning.value = false
        }
    }

    override fun onCleared() {
        cleared = true
        // A merge still running reads the copy to its end and deletes it then.
        if (!importing.value) deleteBrowseCopy()
    }

    /** The page is handed a cache copy made by the picker; it goes once nothing reads it. */
    private fun deleteBrowseCopy() {
        try {
            if (archive.name.startsWith("temp_browse_")) archive.delete()
        } catch (e: Exception) {
            Log.w(TAG, "The browse copy could not be deleted", e)
        }
    }

    private companion object {
        val mergeLock = Mutex()
        val mergeRunning = MutableStateFlow(false)
    }
}
