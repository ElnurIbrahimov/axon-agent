package me.rerere.rikkahub.service.chat

import android.content.Context
import kotlin.uuid.Uuid
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import me.rerere.ai.provider.ProviderManager
import me.rerere.rikkahub.data.ai.memory.JournalStore
import me.rerere.rikkahub.data.commitments.CommitmentStore
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.MemoryRepository

/**
 * What [ChatAuxJobController] uses from the chat engine (B9, E3): the stores its background jobs
 * read and write (titles, memories, commitments, the profile), the chat as it stands and the
 * field-targeted title write. Built by ChatService the way [RoomHost] is.
 */
internal interface AuxHost {
    val context: Context
    val settingsStore: SettingsStore
    val providerManager: ProviderManager
    val memoryRepository: MemoryRepository
    val journalStore: JournalStore
    val commitmentStore: CommitmentStore
    val conversationRepo: ConversationRepository

    fun getConversationFlow(conversationId: Uuid): StateFlow<Conversation>

    /** The live chat when a session holds it, else null (nothing is opened). */
    fun peekConversationState(conversationId: Uuid): Conversation?

    /** The title only (ChatService.renameConversation): never a whole-row save. */
    suspend fun renameConversation(conversationId: Uuid, title: String)
    fun mutexFor(conversationId: Uuid): Mutex

    /** Whether a reply is being written in the chat now. */
    fun isGenerating(conversationId: Uuid): Boolean
    suspend fun saveConversation(conversationId: Uuid, conversation: Conversation)
}
