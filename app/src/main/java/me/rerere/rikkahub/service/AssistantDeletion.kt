package me.rerere.rikkahub.service

import android.content.Context
import android.util.Log
import androidx.core.net.toUri
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.ListSerializer
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.entity.ChatBinReason
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.repository.ChatBinNote
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.sync.PendingRestore
import me.rerere.rikkahub.utils.JsonInstant
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

/**
 * Deleting an assistant, in an order a crash cannot strand. A record of the deletion (the
 * assistant as it was) is written before it leaves the list; then its chats go, one by one, into
 * "Recently deleted", then its memories, then its files, and the record last. A process killed
 * midway, or during the undo window, finishes the deletion at the next start instead of leaving
 * chats under an assistant no list shows.
 */
class AssistantDeletion(
    private val context: Context,
    private val settingsStore: SettingsStore,
    private val chatService: ChatService,
    private val memoryRepository: MemoryRepository,
    private val filesManager: FilesManager,
) {
    private val lock = Mutex()

    /** Deletions begun in this process: their undo window may still be open, so a start-up resume leaves them alone. */
    private val begunHere = ConcurrentHashMap.newKeySet<Uuid>()

    private val file: File get() = File(context.noBackupFilesDir, FILE_NAME)

    /** Records [assistant]'s deletion; call it before the assistant leaves the list. */
    suspend fun begin(assistant: Assistant) {
        begunHere += assistant.id
        lock.withLock { write(read().filterNot { it.id == assistant.id } + assistant) }
    }

    /** The deletion did not happen (an undo, or the last assistant, which stays): its record goes. */
    suspend fun cancel(assistantId: Uuid) {
        lock.withLock { write(read().filterNot { it.id == assistantId }) }
        begunHere -= assistantId
    }

    /**
     * Deletes [assistant]'s chats (each into "Recently deleted"), its memories and its files, then
     * the record. A failure leaves the record, so the next start goes on from where it stopped.
     */
    suspend fun finish(assistant: Assistant) {
        chatService.deleteConversationsOfAssistant(assistant.id, ChatBinNote(ChatBinReason.ASSISTANT_DELETED, assistant.name))
        memoryRepository.deleteMemoriesOfAssistant(assistant.id.toString())
        // The reserved profile row lives under its own scope.
        memoryRepository.deleteMemoriesOfAssistant(MemoryRepository.profileScopeOf(assistant.id.toString()))
        val files = buildList {
            (assistant.avatar as? Avatar.Image)?.let { add(it.url.toUri()) }
            assistant.background?.let { add(it.toUri()) }
        }
        if (files.isNotEmpty()) filesManager.deleteChatFiles(files)
        cancel(assistant.id)
    }

    /**
     * At start: a recorded assistant no longer in the list is finished; one that is listed again
     * (an undo whose record outlived it) only loses its record. Nothing runs while the settings
     * cannot be read.
     */
    suspend fun resumePending() {
        val pending = lock.withLock { read() }.filterNot { it.id in begunHere }
        if (pending.isEmpty()) return
        val settings = settingsStore.settingsFlowRaw.first()
        if (settings.init) return
        val listed = settings.assistants.mapTo(HashSet()) { it.id }
        for (assistant in pending) {
            if (assistant.id in listed) {
                cancel(assistant.id)
            } else {
                Log.i(TAG, "finishing the deletion of assistant ${assistant.id} that a restart cut short")
                finish(assistant)
            }
        }
    }

    private fun read(): List<Assistant> {
        val stored = file.takeIf { it.isFile } ?: return emptyList()
        return runCatching { JsonInstant.decodeFromString(ListSerializer(Assistant.serializer()), stored.readText()) }
            .onFailure { Log.w(TAG, "pending assistant deletions unreadable; they are not resumed", it) }
            .getOrDefault(emptyList())
    }

    private fun write(pending: List<Assistant>) {
        if (pending.isEmpty()) {
            file.delete()
        } else {
            PendingRestore.writeDurably(file, JsonInstant.encodeToString(ListSerializer(Assistant.serializer()), pending))
        }
    }

    companion object {
        private const val TAG = "AssistantDeletion"
        internal const val FILE_NAME = "pending-assistant-deletes.json"
    }
}
