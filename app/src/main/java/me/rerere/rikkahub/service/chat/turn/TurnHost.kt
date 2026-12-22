package me.rerere.rikkahub.service.chat.turn

import android.content.Context
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.GenerationLoop
import me.rerere.rikkahub.data.ai.ReflectionPolicy
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.ai.tools.ChatToolFactory
import me.rerere.rikkahub.data.ai.transformers.TemplateTransformer
import me.rerere.rikkahub.data.ai.transformers.WorkspaceReminderTransformer
import me.rerere.rikkahub.data.companion.CompanionPreferences
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.service.AuxJobKind
import me.rerere.rikkahub.service.ChatErrorOrigin
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.ChatStreamingPersistence
import me.rerere.rikkahub.service.ConversationSession
import me.rerere.rikkahub.service.DeletedConversationLedger
import me.rerere.rikkahub.service.chat.ChatApprovalController
import me.rerere.rikkahub.service.chat.ChatAuxJobController
import me.rerere.rikkahub.service.chat.ChatCompactionController
import me.rerere.rikkahub.service.chat.ChatConversationMutationController
import me.rerere.rikkahub.service.chat.ChatNotificationController
import me.rerere.rikkahub.service.chat.ChatRoomOrchestrator
import me.rerere.rikkahub.service.chat.ChatToolAssembly
import me.rerere.rikkahub.service.chat.LongTaskBudget

/**
 * What a chat turn ([TurnRunner] and its steps) uses from the chat engine: the chats, the stores
 * and the engine's other parts, never the whole ChatService. Built by ChatService the way RoomHost is.
 */
internal interface TurnHost : TurnChats, TurnStores, TurnParts

/** The chats as they stand: live state, sessions, saves, error cards, notes and long tasks. */
internal interface TurnChats {
    val context: Context
    val appScope: CoroutineScope
    val streamingPersistence: ChatStreamingPersistence
    val deletedConversations: DeletedConversationLedger

    /** Opens a session for the chat when it has none. */
    fun getConversationFlow(conversationId: Uuid): StateFlow<Conversation>
    fun updateConversationState(conversationId: Uuid, update: (Conversation) -> Conversation)
    fun getOrCreateSession(conversationId: Uuid): ConversationSession

    /** The chat's open session, or null when none is open (nothing is created). */
    fun sessionOf(conversationId: Uuid): ConversationSession?
    suspend fun saveConversation(conversationId: Uuid, conversation: Conversation)
    suspend fun saveLiveState(conversationId: Uuid)
    suspend fun saveSettledState(conversationId: Uuid)
    fun addError(
        error: Throwable,
        conversationId: Uuid?,
        title: String? = null,
        origin: ChatErrorOrigin = ChatErrorOrigin.ACTION,
    )

    /** The app is on screen, and which chats are. */
    val isForeground: StateFlow<Boolean>
    val conversationsOnScreen: Set<Uuid>

    /** Takes the notes he sent while the turn runs (ChatService.steer); null when there are none. */
    fun takeSteerNotes(conversationId: Uuid): List<ChatService.SteerNote>?
    fun persistQueuedInput(conversationId: Uuid)
    fun sendMessage(conversationId: Uuid, content: List<UIMessagePart>, ownerTyped: Boolean, webTurn: Boolean)

    /** Replies already continued once after a dropped stream. */
    val autoContinuedReplies: MutableSet<Uuid>

    val longTasks: StateFlow<Map<Uuid, LongTaskBudget>>
    fun longTaskDeadline(conversationId: Uuid): Long?
    fun endLongTask(conversationId: Uuid)
}

/** The stores a turn reads and writes. */
internal interface TurnStores {
    val settingsStore: SettingsStore
    val conversationRepo: ConversationRepository
    val memoryRepository: MemoryRepository
    val companionPreferences: CompanionPreferences
}

/** The engine's other parts, and the helpers of ChatService a turn calls. */
internal interface TurnParts {
    val generationLoop: GenerationLoop
    val approval: ChatApprovalController
    val compactionController: ChatCompactionController
    val aux: ChatAuxJobController
    val notifications: ChatNotificationController
    val toolAssembly: ChatToolAssembly
    val mutations: ChatConversationMutationController
    val rooms: ChatRoomOrchestrator
    val mcpManager: McpManager
    val chatToolFactory: ChatToolFactory
    val templateTransformer: TemplateTransformer
    val workspaceReminderTransformer: WorkspaceReminderTransformer

    fun launchAuxJob(conversationId: Uuid, kind: AuxJobKind, block: suspend () -> Unit): Job
    suspend fun awaitForegroundWorkReady()

    // ---- the questions the loop asks for each tool call ----
    fun isHeadlessPerCallConsentBlock(conversationId: Uuid, toolName: String, argsJson: String): Boolean
    suspend fun isToolAutoApproved(
        conversationId: Uuid,
        toolName: String,
        chatGrantSuspended: Boolean,
        yoloTripwire: Boolean,
    ): Boolean
    suspend fun workspaceDownloadOn(workspaceId: Uuid?): Boolean

    // ---- recall ----
    suspend fun shareRoomQueryEmbedding(conversationId: Uuid, query: String)
    fun roomPrivateHitsOf(own: List<AssistantMemory>, conversationKey: String): List<AssistantMemory>
    suspend fun checkMemoryRelevance(
        conversationId: Uuid,
        message: String,
        recalled: List<AssistantMemory>,
        settings: Settings,
    ): List<AssistantMemory>

    // ---- a forced stop and the turn's end ----
    suspend fun reflectOnMessages(
        conversationId: Uuid,
        stopReason: String,
        messages: List<UIMessage>,
    ): ReflectionPolicy.Outcome
    suspend fun attachReflectionAnnotation(conversationId: Uuid, messageId: Uuid, gaveUp: Boolean, note: String)
    fun maybeAnnounceBudgetAlert(conversationId: Uuid, assistant: Assistant, conversation: Conversation)
}
