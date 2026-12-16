package me.rerere.rikkahub.service.chat

import kotlin.uuid.Uuid
import me.rerere.rikkahub.data.model.Conversation

/**
 * What [ChatCompactionController] uses from the chat engine (B9, E3): the chat as it stands, the
 * compaction lock, the stores and the foreground hold a manual compaction runs under. Built by
 * ChatService the way [RoomHost] is.
 */
internal interface CompactionHost {
    val context: android.content.Context
    val appScope: kotlinx.coroutines.CoroutineScope
    val settingsStore: me.rerere.rikkahub.data.datastore.SettingsStore
    val conversationRepo: me.rerere.rikkahub.data.repository.ConversationRepository
    val providerManager: me.rerere.ai.provider.ProviderManager
    val foregroundWorkTracker: me.rerere.rikkahub.service.ForegroundWorkTracker

    suspend fun awaitForegroundWorkReady()
    fun compactionMutexFor(conversationId: Uuid): kotlinx.coroutines.sync.Mutex
    fun getConversationFlow(conversationId: Uuid): kotlinx.coroutines.flow.StateFlow<Conversation>
    fun updateConversationState(conversationId: Uuid, update: (Conversation) -> Conversation)
    fun addError(error: Throwable, conversationId: Uuid?, title: String?)
}
