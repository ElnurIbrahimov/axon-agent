package me.rerere.rikkahub.ui.pages.backup.browser

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.sync.BackupBrowser
import me.rerere.rikkahub.utils.UiState
import java.io.File

data class BrowserImportResult(
    val conversationsImported: Int,
    val conversationsSkipped: Int,
    val conversationsFailed: Int,
    val assistantsImported: Int,
)

class BackupBrowserVM(
    private val path: String,
    /** The archive is his own set-aside damaged database: read as far as it reads, not refused. */
    private val salvage: Boolean = false,
    /** The set-aside folder being salvaged; a merge from it ends only that folder's notice. */
    private val setAsideFolder: String = "",
    private val browser: BackupBrowser,
) : ViewModel() {

    private val archive = File(path)

    val state = MutableStateFlow<UiState<BackupBrowser.ArchiveInfo>>(UiState.Loading)
    val selectedConversations = MutableStateFlow<Set<String>>(emptySet())
    val selectedAssistants = MutableStateFlow<Set<String>>(emptySet())
    val importing = MutableStateFlow(false)
    val result = MutableStateFlow<BrowserImportResult?>(null)

    init {
        load()
    }

    fun load() {
        viewModelScope.launch {
            state.value = UiState.Loading
            runCatching {
                if (!archive.isFile) error("The backup file is no longer available")
                browser.inspect(archive, trustedCopy = salvage)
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
            runCatching {
                val conversations = browser.importConversations(
                    archive,
                    selectedConversations.value,
                    trustedCopy = salvage,
                    setAsideFolder = setAsideFolder,
                )
                val assistants = browser.importAssistants(archive, selectedAssistants.value)
                BrowserImportResult(
                    conversationsImported = conversations.imported,
                    conversationsSkipped = conversations.skipped,
                    conversationsFailed = conversations.failed,
                    assistantsImported = assistants,
                )
            }.onSuccess {
                result.value = it
                selectedConversations.value = emptySet()
                selectedAssistants.value = emptySet()
                load()
            }.onFailure {
                state.value = UiState.Error(it)
            }
            importing.value = false
        }
    }

    override fun onCleared() {
        // The page is handed a cache copy made by the picker; clean it up on the way out.
        runCatching {
            if (archive.name.startsWith("temp_browse_")) archive.delete()
        }
    }
}
