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
import me.rerere.rikkahub.data.model.isCrewMember
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.service.AssistantDeletion

/** How long a deleted assistant can be brought back (the snackbar's long duration). */
internal const val ASSISTANT_DELETE_UNDO_MS = 10_000L

class AssistantVM(
    private val settingsStore: SettingsStore,
    private val memoryRepository: MemoryRepository,
    private val filesManager: FilesManager,
    private val assistantDeletion: AssistantDeletion,
    private val appScope: me.rerere.rikkahub.AppScope,
) : ViewModel() {
    /** A deletion waiting out its undo window; its chats, memories and files are still there. */
    private class PendingRemoval(val assistant: Assistant, val job: kotlinx.coroutines.Job) {
        @Volatile var index: Int = -1

        /** The leads' seats that linked to it, taken out with it (B7), for an undo. */
        @Volatile var seats: List<RemovedSeat> = emptyList()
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
     * so leaving the screen does not cancel it, and is recorded before the assistant leaves the
     * list, so a restart in the middle finishes it ([AssistantDeletion]).
     */
    fun removeAssistant(assistant: Assistant) {
        lateinit var pending: PendingRemoval
        val job = appScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            kotlinx.coroutines.delay(ASSISTANT_DELETE_UNDO_MS)
            if (pendingRemovals.remove(assistant.id, pending)) {
                try {
                    assistantDeletion.finish(assistant)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    android.util.Log.w("AssistantVM", "deleting assistant ${assistant.id} stopped midway; the next start goes on", e)
                }
            }
        }
        pending = PendingRemoval(assistant, job)
        pendingRemovals[assistant.id] = pending
        appScope.launch {
            assistantDeletion.begin(assistant)
            var removed = false
            settingsStore.update { stored ->
                pending.index = stored.assistants.indexOfFirst { it.id == assistant.id }
                pending.seats = stored.seatsLinkingTo(assistant.id)
                stored.removingAssistant(assistant.id).also { removed = it !== stored }
            }
            // The last assistant is never removed, so its chats and memories are never deleted.
            if (removed) {
                job.start()
            } else {
                pendingRemovals.remove(assistant.id, pending)
                job.cancel()
                assistantDeletion.cancel(assistant.id)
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
                        .restoringSeats(pending.seats)
                }
            }
            // Back in the list first: a restart between the two then only drops a stale record.
            assistantDeletion.cancel(assistantId)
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
 * Settings without the assistant [id]. The last assistant one can chat with stays (the app needs
 * one; crew members do not count, they are hidden), and when the selected one goes, the first one
 * left that is not a crew member is selected.
 */
internal fun Settings.removingAssistant(id: kotlin.uuid.Uuid): Settings {
    val left = assistants.filter { it.id != id }
    if (left.size == assistants.size) return this
    val pickable = left.filterNot { it.isCrewMember() }
    if (pickable.isEmpty()) return this
    // B7 design §3.6: the seats linking to it go in the same write; a seat with no member would
    // only fail at dispatch.
    val unseated = left.map { lead ->
        if (lead.subAgents.none { it.linkedAssistantId == id }) lead else lead.copy(subAgents = lead.subAgents.filterNot { it.linkedAssistantId == id })
    }
    return copy(assistants = unseated, assistantId = if (assistantId == id) pickable.first().id else assistantId)
}

/** A lead's seat taken out with the assistant it linked to: which lead, where in its roster, the seat. */
internal data class RemovedSeat(val leadId: kotlin.uuid.Uuid, val index: Int, val seat: me.rerere.rikkahub.subagent.SubAgentProfile)

/** Every lead's seat linking to [id], with where it sat (for an undo of [removingAssistant]). */
internal fun Settings.seatsLinkingTo(id: kotlin.uuid.Uuid): List<RemovedSeat> = assistants.flatMap { lead ->
    lead.subAgents.mapIndexedNotNull { index, seat -> if (seat.linkedAssistantId == id) RemovedSeat(lead.id, index, seat) else null }
}

/** [seats] back where they sat, on leads that are still here; a seat already there is left as it is. */
internal fun Settings.restoringSeats(seats: List<RemovedSeat>): Settings {
    val missing = seats.filter { removed ->
        assistants.any { lead -> lead.id == removed.leadId && lead.subAgents.none { it.id == removed.seat.id } }
    }
    if (missing.isEmpty()) return this
    return copy(
        assistants = assistants.map { lead ->
            val mine = missing.filter { it.leadId == lead.id }.sortedBy { it.index }
            if (mine.isEmpty()) {
                lead
            } else {
                val roster = lead.subAgents.toMutableList()
                mine.forEach { roster.add(it.index.coerceIn(0, roster.size), it.seat) }
                lead.copy(subAgents = roster)
            }
        },
    )
}
