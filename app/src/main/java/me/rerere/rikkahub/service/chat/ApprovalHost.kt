package me.rerere.rikkahub.service.chat

import android.content.Context
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.preferences.ToolApprovalPreferences
import me.rerere.rikkahub.data.preferences.ToolApprovalStatsStore
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.service.ChatErrorOrigin
import me.rerere.rikkahub.service.ConversationSession
import me.rerere.rikkahub.service.ForegroundWorkTracker
import me.rerere.rikkahub.service.ReplyMark
import me.rerere.rikkahub.service.TurnAttempt
import me.rerere.rikkahub.service.TurnDone

/**
 * What [ChatApprovalController] uses from the chat engine (B9, E3): the approvals, reruns and
 * pending-tool repairs reach the sessions, the saves and the turn's resume through this, never
 * the whole ChatService. Built by ChatService the way [RoomHost] is.
 */
internal interface ApprovalHost {
    val context: Context
    val appScope: CoroutineScope
    val settingsStore: SettingsStore
    val conversationRepo: ConversationRepository
    val workspaceRepository: WorkspaceRepository
    val toolApprovalPreferences: ToolApprovalPreferences
    val toolApprovalStats: ToolApprovalStatsStore
    val foregroundWorkTracker: ForegroundWorkTracker

    suspend fun awaitForegroundWorkReady()

    // ---- sessions and saves ----
    fun mutexFor(conversationId: Uuid): Mutex
    fun getOrCreateSession(conversationId: Uuid): ConversationSession

    /** The chat's open session, or null when none is open (nothing is created). */
    fun sessionOf(conversationId: Uuid): ConversationSession?
    fun removeSession(conversationId: Uuid)
    suspend fun ensureHydrated(conversationId: Uuid)
    fun getConversationFlow(conversationId: Uuid): StateFlow<Conversation>
    fun updateConversationState(conversationId: Uuid, update: (Conversation) -> Conversation)
    suspend fun saveConversation(conversationId: Uuid, conversation: Conversation)
    suspend fun saveSettledState(conversationId: Uuid)
    suspend fun clearCompactionIfPrefixChanged(
        conversationId: Uuid,
        before: List<MessageNode>,
        after: List<MessageNode>,
        reason: String,
    )

    // ---- the turn an answer resumes ----
    fun beginMainGeneration(conversationId: Uuid)
    fun replyMark(conversationId: Uuid): ReplyMark?
    suspend fun reenterReply(conversationId: Uuid, replyId: Uuid?, attempt: TurnAttempt)

    /** Rooms: the member whose turn parked the call goes on (ChatRoomParallel.resume). */
    suspend fun resumeRoomMember(conversationId: Uuid, member: Uuid, messageId: Uuid)
    fun longTaskDeadline(conversationId: Uuid): Long?
    suspend fun continueLongTask(conversationId: Uuid)
    fun endLongTaskOnFailure(conversationId: Uuid)
    suspend fun emitTurnDone(done: TurnDone)
    fun cancelToolApprovalNotification(conversationId: Uuid)
    fun addError(error: Throwable, conversationId: Uuid?, title: String?, origin: ChatErrorOrigin)

    /** The tools a turn of this chat gets (ChatToolAssembly.buildConversationTools). */
    suspend fun conversationTools(
        assistant: Assistant,
        conversationId: Uuid,
        conversation: Conversation,
        model: Model,
        settings: Settings,
        enableWebSearchTools: Boolean,
        validateMcpNames: Boolean,
    ): List<Tool>
}
