package me.rerere.rikkahub.service.chat

import android.content.Context
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.TranslationHandler
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.FolderRepository
import me.rerere.rikkahub.service.ChatStreamingPersistence
import me.rerere.rikkahub.service.ConversationSession
import me.rerere.rikkahub.service.DeletedConversationLedger

/**
 * What [ChatConversationMutationController] uses from the chat engine (B9, E3): the open sessions
 * (read only), the persistence path, the stores and the few engine steps a message edit takes
 * (stop the reply, preprocess his parts, dispatch the queue). Built by ChatService the way
 * [RoomHost] is.
 */
internal interface MutationHost {
    val context: Context
    val appScope: CoroutineScope
    val settingsStore: SettingsStore
    val conversationRepo: ConversationRepository
    val folderRepository: FolderRepository
    val filesManager: FilesManager
    val translationHandler: TranslationHandler
    val providerManager: ProviderManager
    val streamingPersistence: ChatStreamingPersistence
    val deletedConversations: DeletedConversationLedger

    /** The open sessions, by chat (read only: sessions are made with [getOrCreateSession]). */
    val sessions: Map<Uuid, ConversationSession>
    fun getOrCreateSession(conversationId: Uuid): ConversationSession
    fun generatingConversationIds(): Set<Uuid>
    fun getConversationFlow(conversationId: Uuid): StateFlow<Conversation>
    fun persistenceMutexFor(conversationId: Uuid): Mutex
    suspend fun persistLiveState(conversationId: Uuid)
    fun dispatchNextQueuedMessage(conversationId: Uuid): Job?
    suspend fun stopGeneration(conversationId: Uuid)
    fun preprocessUserInputParts(parts: List<UIMessagePart>, assistant: Assistant): List<UIMessagePart>
    fun addError(error: Throwable, conversationId: Uuid?, title: String?)
    suspend fun clearCompactionIfPrefixChanged(
        conversationId: Uuid,
        before: List<MessageNode>,
        after: List<MessageNode>,
        reason: String,
    )
}
