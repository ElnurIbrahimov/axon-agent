package me.rerere.rikkahub.ui.pages.assistant

import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.db.entity.ChatBinReason
import me.rerere.rikkahub.data.repository.ChatBinNote
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.service.ChatService

/** How long a deleted assistant can be brought back (the snackbar's long duration). */
internal const val ASSISTANT_DELETE_UNDO_MS = 10_000L

class AssistantVM(
    private val settingsStore: SettingsStore,
    private val memoryRepository: MemoryRepository,
    private val filesManager: FilesManager,
    private val chatService: ChatService,
    private val appScope: me.rerere.rikkahub.AppScope,
) : ViewModel() {
    /** A deletion waiting out its undo window; its chats, memories and files are still there. */
    private class PendingRemoval(val assistant: Assistant, val job: kotlinx.coroutines.Job) {
        @Volatile var index: Int = -1
    }

    private val pendingRemovals = java.util.concurrent.ConcurrentHashMap<kotlin.uuid.Uuid, PendingRemoval>()

    val settings: StateFlow<Settings> = settingsStore.settingsFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, Settings.dummy())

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

    // Each write applies to the latest stored settings: a snapshot of settings.value can be older
    // than a change made elsewhere meanwhile (a chat locked, a grant given) and would write it back.
    fun addAssistant(assistant: Assistant) {
        viewModelScope.launch {
            settingsStore.update { it.copy(assistants = it.assistants + assistant) }
        }
    }

    /**
     * Hides the assistant at once and deletes its chats, memories and files when the undo window
     * ends ([undoRemoveAssistant] brings it back untouched). The deletion runs on the app scope,
     * so leaving the screen does not cancel it.
     */
    fun removeAssistant(assistant: Assistant) {
        lateinit var pending: PendingRemoval
        val job = appScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            kotlinx.coroutines.delay(ASSISTANT_DELETE_UNDO_MS)
            if (pendingRemovals.remove(assistant.id, pending)) deleteAssistantData(assistant)
        }
        pending = PendingRemoval(assistant, job)
        pendingRemovals[assistant.id] = pending
        appScope.launch {
            var removed = false
            settingsStore.update { stored ->
                pending.index = stored.assistants.indexOfFirst { it.id == assistant.id }
                stored.removingAssistant(assistant.id).also { removed = it !== stored }
            }
            // The last assistant is never removed, so its chats and memories are never deleted.
            if (removed) {
                job.start()
            } else {
                pendingRemovals.remove(assistant.id, pending)
                job.cancel()
            }
        }
    }

    /** Puts a just-deleted assistant back where it was; nothing of it was deleted yet. */
    fun undoRemoveAssistant(assistantId: kotlin.uuid.Uuid) {
        val pending = pendingRemovals.remove(assistantId) ?: return
        pending.job.cancel()
        appScope.launch {
            settingsStore.update { stored ->
                if (stored.assistants.any { it.id == assistantId }) {
                    stored
                } else {
                    val at = pending.index.coerceIn(0, stored.assistants.size)
                    stored.copy(assistants = stored.assistants.toMutableList().apply { add(at, pending.assistant) })
                }
            }
        }
    }

    private suspend fun deleteAssistantData(assistant: Assistant) {
        cleanupAssistantFiles(assistant)
        memoryRepository.deleteMemoriesOfAssistant(assistant.id.toString())
        // The reserved profile row lives under its own scope; the old
        // cleanup only wiped the assistant's pool, so a deleted assistant's profile
        // (and its revision trail) leaked on disk forever.
        memoryRepository.deleteMemoriesOfAssistant(
            MemoryRepository.profileScopeOf(assistant.id.toString())
        )
        // Its chats wait 30 days in "Recently deleted".
        chatService.deleteConversationsOfAssistant(assistant.id, ChatBinNote(ChatBinReason.ASSISTANT_DELETED, assistant.name))
    }

    private fun cleanupAssistantFiles(assistant: Assistant) {
        val uris = buildList {
            (assistant.avatar as? Avatar.Image)?.let { add(it.url.toUri()) }
            assistant.background?.let { add(it.toUri()) }
        }

        if (uris.isNotEmpty()) {
            filesManager.deleteChatFiles(uris)
        }
    }

    fun copyAssistant(assistant: Assistant) {
        viewModelScope.launch {
            // Give the clone its OWN background file (the avatar is reset
            // for exactly this reason): sharing the original's managed file meant deleting
            // the clone - or re-picking its background - deleted the ORIGINAL assistant's
            // background while the original still pointed at the dead URI. A failed copy
            // degrades to "clone without a background", never to shared ownership.
            val copiedBackground = assistant.background?.takeIf { bg ->
                runCatching {
                    val scheme = bg.toUri().scheme
                    scheme == "file" || scheme == "content"
                }.getOrDefault(false)
            }?.let { bg ->
                runCatching {
                    filesManager.createChatFilesByContents(listOf(bg.toUri())).firstOrNull()?.toString()
                }.getOrNull()
            }
            val copiedAssistant = assistant.copy(
                id = kotlin.uuid.Uuid.random(),
                name = "${assistant.name} (Clone)",
                avatar = if(assistant.avatar is Avatar.Image) Avatar.Dummy else assistant.avatar,
                background = copiedBackground,
            )
            settingsStore.update { it.copy(assistants = it.assistants + copiedAssistant) }
        }
    }

    fun getMemories(assistant: Assistant) =
        if (assistant.useGlobalMemory) {
            memoryRepository.getGlobalMemoriesFlow()
        } else {
            memoryRepository.getMemoriesOfAssistantFlow(assistant.id.toString())
        }
}

/**
 * Settings without the assistant [id]. The last assistant stays (the app needs one), and when the
 * selected one goes, the first one left is selected.
 */
internal fun Settings.removingAssistant(id: kotlin.uuid.Uuid): Settings {
    val left = assistants.filter { it.id != id }
    if (left.isEmpty() || left.size == assistants.size) return this
    return copy(assistants = left, assistantId = if (assistantId == id) left.first().id else assistantId)
}
