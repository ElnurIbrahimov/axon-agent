package me.rerere.rikkahub.service

import kotlin.uuid.Uuid
import me.rerere.ai.provider.Model
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.service.chat.ApprovalHost
import me.rerere.rikkahub.service.chat.AuxHost
import me.rerere.rikkahub.service.chat.CompactionHost
import me.rerere.rikkahub.service.chat.MutationHost
import me.rerere.rikkahub.service.chat.NotificationHost
import me.rerere.rikkahub.service.chat.ToolAssemblyHost
import me.rerere.rikkahub.service.chat.isHeadlessPerCallConsentBlock
import me.rerere.rikkahub.service.chat.isToolAutoApproved
import me.rerere.rikkahub.service.chat.turn.TurnHost

// B9 (E3): the narrow hosts ChatService builds for its controllers, the way it builds RoomHost.
// Each names only what its controller uses; none hands over the whole service.

/** What the approval controller sees of the engine. */
internal fun ChatService.approvalHost(): ApprovalHost {
    val engine = this
    return object : ApprovalHost {
        override val context get() = engine.context
        override val appScope get() = engine.appScope
        override val settingsStore get() = engine.settingsStore
        override val conversationRepo get() = engine.conversationRepo
        override val workspaceRepository get() = engine.workspaceRepository
        override val toolApprovalPreferences get() = engine.toolApprovalPreferences
        override val toolApprovalStats get() = engine.toolApprovalStats
        override val foregroundWorkTracker get() = engine.foregroundWorkTracker
        override suspend fun awaitForegroundWorkReady() = engine.awaitForegroundWorkReady()
        override fun mutexFor(conversationId: Uuid) = engine.mutexFor(conversationId)
        override fun getOrCreateSession(conversationId: Uuid) = engine.getOrCreateSession(conversationId)
        override fun sessionOf(conversationId: Uuid) = engine.sessions[conversationId]
        override fun removeSession(conversationId: Uuid) = engine.removeSession(conversationId)
        override suspend fun ensureHydrated(conversationId: Uuid) = engine.ensureHydrated(conversationId)
        override fun getConversationFlow(conversationId: Uuid) = engine.getConversationFlow(conversationId)
        override fun updateConversationState(conversationId: Uuid, update: (Conversation) -> Conversation) =
            engine.updateConversationState(conversationId, update)
        override suspend fun saveConversation(conversationId: Uuid, conversation: Conversation) =
            engine.saveConversation(conversationId, conversation)
        override suspend fun saveSettledState(conversationId: Uuid) = engine.saveSettledState(conversationId)
        override suspend fun clearCompactionIfPrefixChanged(
            conversationId: Uuid,
            before: List<MessageNode>,
            after: List<MessageNode>,
            reason: String,
        ) = engine.clearCompactionIfPrefixChanged(conversationId, before, after, reason)
        override fun beginMainGeneration(conversationId: Uuid) = engine.beginMainGeneration(conversationId)
        override fun replyMark(conversationId: Uuid) = engine.replyMark(conversationId)
        override suspend fun reenterReply(conversationId: Uuid, replyId: Uuid?, attempt: TurnAttempt) =
            engine.turns.reenterReply(conversationId, replyId, attempt)
        override suspend fun resumeRoomMember(conversationId: Uuid, member: Uuid, messageId: Uuid) =
            engine.roomParallel.resume(conversationId, member, messageId)
        override fun longTaskDeadline(conversationId: Uuid) = engine.longTaskDeadline(conversationId)
        override suspend fun continueLongTask(conversationId: Uuid) = engine.continueLongTask(conversationId)
        override fun endLongTaskOnFailure(conversationId: Uuid) = engine.endLongTaskOnFailure(conversationId)
        override suspend fun emitTurnDone(done: TurnDone) = engine._generationDoneFlow.emit(done)
        override fun cancelToolApprovalNotification(conversationId: Uuid) =
            engine.cancelToolApprovalNotification(conversationId)
        override fun addError(error: Throwable, conversationId: Uuid?, title: String?, origin: ChatErrorOrigin) =
            engine.addError(error, conversationId, title = title, origin = origin)
        override suspend fun conversationTools(
            assistant: Assistant,
            conversationId: Uuid,
            conversation: Conversation,
            model: Model,
            settings: Settings,
            enableWebSearchTools: Boolean,
            validateMcpNames: Boolean,
        ) = engine.toolAssembly.buildConversationTools(
            assistant = assistant,
            conversationId = conversationId,
            conversation = conversation,
            model = model,
            settings = settings,
            enableWebSearchTools = enableWebSearchTools,
            validateMcpNames = validateMcpNames,
        )
    }
}

/** What the notification controller sees of the engine. */
internal fun ChatService.notificationHost(): NotificationHost {
    val engine = this
    return object : NotificationHost {
        override val context get() = engine.context
        override fun conversation(conversationId: Uuid) = engine.getConversationFlow(conversationId).value
        override fun hidesContentOnLockScreen() =
            engine.settingsStore.settingsFlow.value.displaySetting.hideNotificationContentOnLockScreen
    }
}

/** What the tool assembly sees of the engine. */
internal fun ChatService.toolAssemblyHost(): ToolAssemblyHost {
    val engine = this
    return object : ToolAssemblyHost {
        override val context get() = engine.context
        override val providerManager get() = engine.providerManager
        override val okHttpClient get() = engine.okHttpClient
        override val settingsStore get() = engine.settingsStore
        override val researchRunDao get() = engine.researchRunDao
        override val agentRunRepository get() = engine.agentRunRepository
        override val localTools get() = engine.localTools
        override val skillManager get() = engine.skillManager
        override val conversationRepo get() = engine.conversationRepo
        override val workspaceRepository get() = engine.workspaceRepository
        override val mcpManager get() = engine.mcpManager
        override val toolApprovalPreferences get() = engine.toolApprovalPreferences
        override fun getConversationFlow(conversationId: Uuid) = engine.getConversationFlow(conversationId)
        override fun updateConversationState(conversationId: Uuid, update: (Conversation) -> Conversation) =
            engine.updateConversationState(conversationId, update)
        override fun addError(error: Throwable, conversationId: Uuid?) = engine.addError(error, conversationId)
        override fun loadedMessages(conversationId: Uuid) =
            engine.sessions[conversationId]?.takeIf { it.loaded.value }?.state?.value?.currentMessages
    }
}

/** What the compaction controller sees of the engine. */
internal fun ChatService.compactionHost(): CompactionHost {
    val engine = this
    return object : CompactionHost {
        override val context get() = engine.context
        override val appScope get() = engine.appScope
        override val settingsStore get() = engine.settingsStore
        override val conversationRepo get() = engine.conversationRepo
        override val providerManager get() = engine.providerManager
        override val foregroundWorkTracker get() = engine.foregroundWorkTracker
        override suspend fun awaitForegroundWorkReady() = engine.awaitForegroundWorkReady()
        override fun compactionMutexFor(conversationId: Uuid) = engine.compactionMutexFor(conversationId)
        override fun getConversationFlow(conversationId: Uuid) = engine.getConversationFlow(conversationId)
        override fun updateConversationState(conversationId: Uuid, update: (Conversation) -> Conversation) =
            engine.updateConversationState(conversationId, update)
        override fun addError(error: Throwable, conversationId: Uuid?, title: String?) =
            engine.addError(error, conversationId, title = title)
    }
}

/** What the background jobs (titles, memories, commitments) see of the engine. */
internal fun ChatService.auxHost(): AuxHost {
    val engine = this
    return object : AuxHost {
        override val context get() = engine.context
        override val settingsStore get() = engine.settingsStore
        override val providerManager get() = engine.providerManager
        override val memoryRepository get() = engine.memoryRepository
        override val journalStore get() = engine.journalStore
        override val commitmentStore get() = engine.commitmentStore
        override val conversationRepo get() = engine.conversationRepo
        override fun getConversationFlow(conversationId: Uuid) = engine.getConversationFlow(conversationId)
        override fun peekConversationState(conversationId: Uuid) = engine.peekConversationState(conversationId)
        override suspend fun renameConversation(conversationId: Uuid, title: String) =
            engine.renameConversation(conversationId, title)
        override fun mutexFor(conversationId: Uuid) = engine.mutexFor(conversationId)
        override fun isGenerating(conversationId: Uuid) = engine.sessions[conversationId]?.isGenerating == true
        override suspend fun saveConversation(conversationId: Uuid, conversation: Conversation) =
            engine.saveConversation(conversationId, conversation)
    }
}

/** What the conversation mutations (state, saves, edits, forks) see of the engine. */
internal fun ChatService.mutationHost(): MutationHost {
    val engine = this
    return object : MutationHost {
        override val context get() = engine.context
        override val appScope get() = engine.appScope
        override val settingsStore get() = engine.settingsStore
        override val conversationRepo get() = engine.conversationRepo
        override val folderRepository get() = engine.folderRepository
        override val filesManager get() = engine.filesManager
        override val translationHandler get() = engine.translationHandler
        override val providerManager get() = engine.providerManager
        override val streamingPersistence get() = engine.streamingPersistence
        override val deletedConversations get() = engine.deletedConversations
        override val sessions: Map<Uuid, ConversationSession> get() = engine.sessions
        override fun getOrCreateSession(conversationId: Uuid) = engine.getOrCreateSession(conversationId)
        override fun generatingConversationIds() = engine.generatingConversationIds()
        override fun getConversationFlow(conversationId: Uuid) = engine.getConversationFlow(conversationId)
        override fun persistenceMutexFor(conversationId: Uuid) = engine.persistenceMutexFor(conversationId)
        override suspend fun persistLiveState(conversationId: Uuid) = engine.persistLiveState(conversationId)
        override fun dispatchNextQueuedMessage(conversationId: Uuid) = engine.dispatchNextQueuedMessage(conversationId)
        override suspend fun stopGeneration(conversationId: Uuid) = engine.stopGeneration(conversationId)
        override fun preprocessUserInputParts(parts: List<UIMessagePart>, assistant: Assistant) =
            engine.preprocessUserInputParts(parts, assistant)
        override fun addError(error: Throwable, conversationId: Uuid?, title: String?) =
            engine.addError(error, conversationId, title = title)
        override suspend fun clearCompactionIfPrefixChanged(
            conversationId: Uuid,
            before: List<MessageNode>,
            after: List<MessageNode>,
            reason: String,
        ) = engine.clearCompactionIfPrefixChanged(conversationId, before, after, reason)
    }
}

/** What a chat turn (TurnRunner and its steps) sees of the engine. */
internal fun ChatService.turnHost(): TurnHost {
    val engine = this
    return object : TurnHost {
        // ---- the chats ----
        override val context get() = engine.context
        override val appScope get() = engine.appScope
        override val streamingPersistence get() = engine.streamingPersistence
        override val deletedConversations get() = engine.deletedConversations
        override fun getConversationFlow(conversationId: Uuid) = engine.getConversationFlow(conversationId)
        override fun updateConversationState(conversationId: Uuid, update: (Conversation) -> Conversation) =
            engine.updateConversationState(conversationId, update)
        override fun getOrCreateSession(conversationId: Uuid) = engine.getOrCreateSession(conversationId)
        override fun sessionOf(conversationId: Uuid) = engine.sessions[conversationId]
        override suspend fun saveConversation(conversationId: Uuid, conversation: Conversation) =
            engine.saveConversation(conversationId, conversation)
        override suspend fun saveLiveState(conversationId: Uuid) = engine.saveLiveState(conversationId)
        override suspend fun saveSettledState(conversationId: Uuid) = engine.saveSettledState(conversationId)
        override fun addError(error: Throwable, conversationId: Uuid?, title: String?, origin: ChatErrorOrigin) =
            engine.addError(error, conversationId, title = title, origin = origin)
        override val isForeground get() = engine.isForeground
        override val conversationsOnScreen: Set<Uuid> get() = engine.conversationsOnScreen
        override fun takeSteerNotes(conversationId: Uuid): List<ChatService.SteerNote>? = engine.steerQueues.remove(conversationId)
        override fun persistQueuedInput(conversationId: Uuid) = engine.persistQueuedInput(conversationId)
        override fun sendMessage(conversationId: Uuid, content: List<UIMessagePart>, ownerTyped: Boolean, webTurn: Boolean) =
            engine.sendMessage(conversationId, content, ownerTyped = ownerTyped, webTurn = webTurn)
        override val autoContinuedReplies get() = engine.autoContinuedReplies
        override val longTasks get() = engine.longTasks
        override fun longTaskDeadline(conversationId: Uuid) = engine.longTaskDeadline(conversationId)
        override fun endLongTask(conversationId: Uuid) = engine.endLongTask(conversationId)

        // ---- the stores ----
        override val settingsStore get() = engine.settingsStore
        override val conversationRepo get() = engine.conversationRepo
        override val memoryRepository get() = engine.memoryRepository
        override val companionPreferences get() = engine.companionPreferences

        // ---- the engine's other parts ----
        override val generationLoop get() = engine.generationLoop
        override val approval get() = engine.approval
        override val compactionController get() = engine.compactionController
        override val aux get() = engine.aux
        override val notifications get() = engine.notifications
        override val toolAssembly get() = engine.toolAssembly
        override val mutations get() = engine.mutations
        override val rooms get() = engine.rooms
        override val mcpManager get() = engine.mcpManager
        override val chatToolFactory get() = engine.chatToolFactory
        override val templateTransformer get() = engine.templateTransformer
        override val workspaceReminderTransformer get() = engine.workspaceReminderTransformer
        override fun launchAuxJob(conversationId: Uuid, kind: AuxJobKind, block: suspend () -> Unit) =
            engine.launchAuxJob(conversationId, kind, block)
        override suspend fun awaitForegroundWorkReady() = engine.awaitForegroundWorkReady()
        override fun isHeadlessPerCallConsentBlock(conversationId: Uuid, toolName: String, argsJson: String): Boolean =
            engine.isHeadlessPerCallConsentBlock(conversationId, toolName, argsJson)
        override suspend fun isToolAutoApproved(
            conversationId: Uuid,
            toolName: String,
            chatGrantSuspended: Boolean,
            yoloTripwire: Boolean,
        ): Boolean = engine.isToolAutoApproved(conversationId, toolName, chatGrantSuspended, yoloTripwire)
        override suspend fun workspaceDownloadOn(workspaceId: Uuid?) = engine.workspaceDownloadOn(workspaceId)
        override suspend fun shareRoomQueryEmbedding(conversationId: Uuid, query: String) =
            engine.shareRoomQueryEmbedding(conversationId, query)
        override fun roomPrivateHitsOf(own: List<AssistantMemory>, conversationKey: String) =
            engine.roomPrivateHitsOf(own, conversationKey)
        override suspend fun checkMemoryRelevance(
            conversationId: Uuid,
            message: String,
            recalled: List<AssistantMemory>,
            settings: Settings,
        ) = engine.checkMemoryRelevance(conversationId, message, recalled, settings)
        override suspend fun reflectOnMessages(conversationId: Uuid, stopReason: String, messages: List<UIMessage>) =
            engine.reflectOnMessages(conversationId, stopReason, messages)
        override suspend fun attachReflectionAnnotation(
            conversationId: Uuid,
            messageId: Uuid,
            gaveUp: Boolean,
            note: String,
        ) = engine.attachReflectionAnnotation(conversationId, messageId, gaveUp, note)
        override fun maybeAnnounceBudgetAlert(conversationId: Uuid, assistant: Assistant, conversation: Conversation) =
            engine.maybeAnnounceBudgetAlert(conversationId, assistant, conversation)
    }
}
