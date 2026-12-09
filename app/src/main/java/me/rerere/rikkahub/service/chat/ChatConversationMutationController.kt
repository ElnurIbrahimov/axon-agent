package me.rerere.rikkahub.service.chat

import me.rerere.rikkahub.data.usage.generateBackgroundText
import android.util.Log
import kotlin.uuid.Uuid
import kotlinx.coroutines.Dispatchers
import androidx.core.net.toUri
import me.rerere.rikkahub.service.PANEL_ANSWER_MAX_CHARS
import me.rerere.rikkahub.service.PANEL_MAX_MODELS
import me.rerere.rikkahub.service.PANEL_PROMPT_MAX_CHARS
import me.rerere.rikkahub.service.PANEL_THREAD_MAX_TURNS
import me.rerere.rikkahub.service.PANEL_TIMEOUT_MS
import me.rerere.rikkahub.service.backgroundTextGenerationParams
import me.rerere.rikkahub.service.briefRequestLabel
import me.rerere.rikkahub.service.compactBriefPrompts
import me.rerere.rikkahub.service.stripCronDirectiveFromConversation
import me.rerere.ai.ui.isEmptyInputMessage
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.datastore.findProvider
import kotlinx.coroutines.awaitAll
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.addVariant
import me.rerere.rikkahub.data.model.markBranched
import me.rerere.rikkahub.data.model.switchVariant
import me.rerere.rikkahub.data.model.localFileUrls
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.createForkConversation
import me.rerere.rikkahub.service.panelMessagesFor
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.web.BadRequestException
import me.rerere.rikkahub.web.NotFoundException
import java.util.Locale

/**
 * I8.3 - conversation state, persistence and message operations extracted from
 * ChatService. The service reaches this controller through `by lazy` construction and
 * keeps one-line delegates for the public entry points other components call.
 */
/** Same tag value as the pre-split code so logcat continuity is kept. */
private const val TAG = "ChatService"

/**
 * The URL a forked message part gets. A file in the app's own chat folders is copied, so the two
 * chats own separate files. Anything else keeps its URL and is never copied: a fork must not pull
 * a credential store or another folder's file into uploads, where the web file route serves it.
 */
internal fun forkedFileUrl(url: String, filesDir: java.io.File, copy: (String) -> String?): String {
    if (!url.startsWith("file:")) return url
    val file = runCatching { java.io.File(java.net.URI(url)) }.getOrNull() ?: return url
    if (me.rerere.rikkahub.data.files.FileUtils.chatOwnedRelativePath(filesDir, file) == null) return url
    return copy(url) ?: url
}

internal class ChatConversationMutationController(private val service: ChatService) {
    // ---- 对话状态更新 ----

    internal fun updateConversation(conversationId: Uuid, conversation: Conversation) {
        if (conversation.id != conversationId) return
        val session = service.getOrCreateSession(conversationId)
        checkFilesDelete(conversation, session.state.value)
        session.state.value = conversation
    }

    fun updateConversationState(conversationId: Uuid, update: (Conversation) -> Conversation) {
        // Atomic compare-and-set via StateFlow.update so two concurrent writers can't
        // race on read-modify-write (each reading the SAME pre-state and overwriting
        // each other). Also routes through checkFilesDelete so attached files keep
        // being garbage-collected when removed from the conversation.
        val session = service.getOrCreateSession(conversationId)
        var change: Pair<Conversation, Conversation>? = null
        session.state.update { current ->
            val next = update(current)
            if (next.id != conversationId) {
                change = null
                current
            } else {
                change = current to next
                next
            }
        }
        // After the update landed: StateFlow.update may run its lambda more than once, and a
        // deletion from a discarded attempt could not be undone.
        change?.let { (previous, next) -> if (previous !== next) checkFilesDelete(next, previous) }
    }

    /**
     * Phase A full-protocol round - persist the per-chat memory toggle. [updateConversationState]
     * alone only mutates the in-memory session; the 5s idle timeout drops it and the next open
     * reloads the row from the DB, so the toggle silently reverted (privacy-relevant: memory
     * kept injecting into a chat the user had switched it off for). Sync the in-memory copy
     * first (same rationale as [moveConversationToFolder] - a later whole-object save picks up
     * the new value), then write the column.
     */
    suspend fun setConversationMemoryEnabled(conversationId: Uuid, enabled: Boolean?) {
        if (service.sessions.containsKey(conversationId)) {
            updateConversationState(conversationId) { it.copy(memoryEnabled = enabled) }
        }
        service.conversationRepo.updateConversationMemoryEnabled(conversationId, enabled)
    }

    /**
     * Pin writes sync the live session before the column write (same
     * rationale as [moveConversationToFolder]): the REST route used to persist a whole
     * possibly-stale row snapshot and the drawer path left the in-memory copy stale, so a
     * later whole-object save could revert the pin in either direction.
     */
    suspend fun setConversationPinned(conversationId: Uuid, pinned: Boolean) {
        if (service.sessions.containsKey(conversationId)) {
            updateConversationState(conversationId) { it.copy(isPinned = pinned) }
        }
        service.conversationRepo.updatePinStatus(conversationId, pinned)
    }

    /**
     * 移动会话到文件夹（folderId 为 null 表示移出到未归类）。
     *
     * 若该会话当前有活跃 session（正在查看或后台生成），先同步内存态再落库：
     * 否则仅改数据库 folder_id，而内存里那份 Conversation 仍是旧 folderId，
     * 后续任意 saveConversation(id, state.value) 会用整对象把 folder_id 覆盖回旧值，导致移动丢失。
     * 先改内存可确保这段窗口内的整对象保存也带上新 folderId。
     */
    suspend fun moveConversationToFolder(conversationId: Uuid, folderId: Uuid?) {
        if (service.sessions.containsKey(conversationId)) {
            updateConversationState(conversationId) { it.copy(folderId = folderId) }
        }
        service.conversationRepo.updateConversationFolderId(conversationId, folderId)
    }

    /**
     * 重命名会话。若该会话当前有活跃 session，先同步内存态再落库：
     * 否则仅改数据库标题，内存里那份 Conversation 仍是旧标题，
     * 后续任意 saveConversation(id, state.value) 会用整对象把标题覆盖回旧值，导致重命名丢失。
     */
    suspend fun renameConversation(conversationId: Uuid, title: String) {
        if (service.sessions.containsKey(conversationId)) {
            updateConversationState(conversationId) { it.copy(title = title) }
        }
        service.conversationRepo.renameConversation(conversationId, title)
    }

    /**
     * 文件夹内是否存在正在生成回复的会话。
     * 仅活跃 session 可能在生成；内存态 folderId 为权威（移动会先同步内存态）。
     */
    fun hasGeneratingConversationInFolder(folderId: Uuid): Boolean {
        return service.sessions.values.any { it.isGenerating && it.state.value.folderId == folderId }
    }

    /**
     * 删除文件夹（folder_id 归属会被清空，会话本身保留）。
     *
     * 先把内存中归属该文件夹的活跃 session folderId 置空，再删库：
     * 否则 clearFolder 只改了数据库，而活跃 session 内存态仍指向该文件夹，
     * 后续整对象保存会写回一个已被删除的 folder_id，导致会话在列表中悬空。
     */
    suspend fun deleteFolder(folderId: Uuid) {
        service.sessions.values
            .filter { it.state.value.folderId == folderId }
            .forEach { updateConversationState(it.id) { c -> c.copy(folderId = null) } }
        service.folderRepository.deleteFolder(folderId)
    }

    private fun checkFilesDelete(newConversation: Conversation, oldConversation: Conversation) {
        val session = service.sessions[newConversation.id]
        val queuedFiles = (session?.messageQueue?.state?.value?.messages.orEmpty() +
                listOfNotNull(session?.submittingMessage))
            .flatMap { it.parts }.localFileUrls()
        val deletedFiles = me.rerere.rikkahub.data.model.filesDroppedBy(oldConversation, newConversation, queuedFiles)
            .map { it.toUri() }
        if (deletedFiles.isNotEmpty()) {
            service.filesManager.deleteChatFiles(deletedFiles, immediate = newConversation.isEphemeral)
            Log.w(TAG, "checkFilesDelete: $deletedFiles")
        }
    }

    /**
     * Phase 8.4 - session-aware save for callers that do NOT own the session. Returns
     * true when a live session existed and the save ran through the normal persistence
     * path, so the in-memory copy moved with the row and no 500 ms stream snapshot can
     * revert the change; false when no session exists (the caller may then write the
     * row directly, mirroring the folder/rename single-write path).
     */
    suspend fun saveIfSessionTracked(conversationId: Uuid, conversation: Conversation): Boolean {
        if (!service.sessions.containsKey(conversationId)) return false
        saveConversation(conversationId, conversation)
        return true
    }

    /**
     * Saves the conversation as it is now. Callers that changed one field through
     * [updateConversationState] used to save "the live value" as a snapshot read before the save
     * lock; a reply that ended while the save waited for the lock was put back to its older
     * text, in memory and on disk. The live value is read under the lock now, and while a reply
     * is still being written it is persisted in place instead of swapped in.
     */
    suspend fun saveLiveState(conversationId: Uuid) {
        if (conversationId in service.generatingConversationIds()) {
            service.persistLiveState(conversationId)
            return
        }
        service.persistenceMutexFor(conversationId).withLock {
            persistConversationSnapshot(conversationId, service.getConversationFlow(conversationId).value.copy())
        }
    }

    /**
     * Saves the live state of a reply that is done being written while its job still runs (after
     * Continue, a resume or a long-task round): in place, as [saveLiveState] does then, but without
     * the "interrupted" mark the stream save puts on a reply still being written.
     */
    suspend fun saveSettledState(conversationId: Uuid) {
        service.streamingPersistence.mark(conversationId)
        service.streamingPersistence.persistNow(conversationId, updateSearchIndex = true, settled = true)
    }

    suspend fun saveConversation(conversationId: Uuid, conversation: Conversation) {
        service.persistenceMutexFor(conversationId).withLock {
            val updatedConversation = conversation.copy()
            if (!persistConversationSnapshot(conversationId, updatedConversation)) return@withLock
            updateConversation(conversationId, updatedConversation)
        }
    }

    /**
     * The Daily brief writes every morning into one chat: each run's prompt turn is cut to a
     * short dated line (see [compactBriefPrompts]) instead of dropped, so the briefs never sit
     * back to back on the wire. Reads the live session first: the row can lag right after a
     * reply ends, and writing a lagging copy back would lose the reply.
     */
    suspend fun stripDailyBriefPrompt(conversationId: Uuid, title: String) {
        service.persistenceMutexFor(conversationId).withLock {
            val current = service.sessions[conversationId]?.state?.value?.takeIf { it.messageNodes.isNotEmpty() }
                ?: service.conversationRepo.getConversationById(conversationId)
                ?: return@withLock
            val compacted = compactBriefPrompts(current, briefRequestLabel(), title)
            if (compacted === current) return@withLock
            if (!persistConversationSnapshot(conversationId, compacted)) return@withLock
            service.sessions[conversationId]?.let { it.state.value = compacted }
        }
    }

    /**
     * Brief round - ordinary scheduled jobs keep their prompt as the visible task text,
     * but the `[System] ...` delivery directive is machinery and must not show in any
     * chat. Removes it in place from the first user turn; no-op when absent.
     */
    suspend fun stripCronDeliveryDirective(conversationId: Uuid) {
        service.persistenceMutexFor(conversationId).withLock {
            val current = service.conversationRepo.getConversationById(conversationId) ?: return@withLock
            val stripped = stripCronDirectiveFromConversation(current)
            if (stripped == current) return@withLock
            persistConversationSnapshot(conversationId, stripped)
            service.sessions[conversationId]?.let { it.state.value = stripped }
        }
    }

    /**
     * The live conversation state: the durable row can lag behind the in-memory session right
     * after a generation job clears (the done-handler's aux saves persist a full snapshot
     * moments later), so reading only the row there yields a stale transcript with none of
     * the session's messages. Null when no session is active (callers fall back to the
     * repository row).
     */
    fun peekConversationState(conversationId: Uuid): Conversation? =
        service.sessions[conversationId]?.state?.value

    /** Room write shared by explicit saves and stream snapshots. Caller holds the persistence mutex. */
    internal suspend fun persistConversationSnapshot(
        conversationId: Uuid,
        conversation: Conversation,
        updateSearchIndex: Boolean = true,
    ): Boolean {
        // A deleted conversation must never be resurrected by a
        // straggler: the !exists insert branch re-created the row within ~500 ms of a
        // delete while the model kept generating. Refuse both insert and update.
        if (service.deletedConversations.isDeleted(conversationId)) {
            Log.d(TAG, "persistConversationSnapshot: refusing write for deleted conversation $conversationId")
            return false
        }
        val exists = service.conversationRepo.existsConversationById(conversation.id)
        if (!exists && conversation.title.isBlank() && conversation.messageNodes.isEmpty()) {
            return false // 新会话且为空时不保存
        }
        // Refuse to overwrite a non-empty stored row with an empty in-memory snapshot.
        // This is the silent-data-loss guard: handleToolApproval / stopGeneration / etc.
        // could be called against an unhydrated session (post-restart), build an empty
        // updatedConversation, and call saveConversation. Without this guard we'd wipe
        // the Pending tool the user was trying to approve.
        if (exists && conversation.messageNodes.isEmpty()) {
            // Unreadable is not empty: when the stored row can't be read, assume it has content
            // and refuse, rather than write an empty chat over it.
            val storedHasContent = runCatching {
                service.conversationRepo.getConversationById(conversation.id)?.messageNodes?.isNotEmpty() == true
            }.onFailure { Log.w(TAG, "saveConversation: stored row of $conversationId unreadable; keeping it", it) }
                .getOrDefault(true)
            if (storedHasContent) {
                Log.w(TAG, "saveConversation: refusing to overwrite non-empty $conversationId with empty snapshot — likely an unhydrated session")
                return false
            }
        }

        if (!exists) {
            service.conversationRepo.insertConversation(
                conversation = conversation,
                updateSearchIndex = updateSearchIndex,
            )
        } else {
            service.conversationRepo.updateConversation(
                conversation = conversation,
                updateSearchIndex = updateSearchIndex,
            )
        }

        // 删除消息或切换分支也可能解除工具审批阻塞，保存成功后重新检查队列。
        // 调度器仍会检查当前生成任务、待审批工具、暂停状态及编辑占位。
        service.dispatchNextQueuedMessage(conversationId)
        return true
    }

    // ---- 翻译消息 ----

    fun translateMessage(
        conversationId: Uuid,
        message: UIMessage,
        targetLanguage: Locale
    ) {
        service.appScope.launch(Dispatchers.IO) {
            try {
                val settings = me.rerere.rikkahub.data.datastore.loadedSettings(service.settingsStore.settingsFlow)

                val messageText = message.parts.filterIsInstance<UIMessagePart.Text>()
                    .joinToString("\n\n") { it.text }
                    .trim()

                if (messageText.isBlank()) return@launch

                // Set loading state for translation
                val loadingText = service.context.getString(R.string.translating)
                updateTranslationField(conversationId, message.id, loadingText)

                service.translationHandler.translateText(
                    settings = settings,
                    sourceText = messageText,
                    targetLanguage = targetLanguage
                ) { translatedText ->
                    // Update translation field in real-time
                    updateTranslationField(conversationId, message.id, translatedText)
                }.collect { /* Final translation already handled in onStreamUpdate */ }

                // Save the conversation after translation is complete
                saveLiveState(conversationId)
            } catch (e: Exception) {
                // Clear translation field on error
                clearTranslationField(conversationId, message.id)
                service.addError(e, conversationId, title = service.context.getString(R.string.error_title_translate_message))
            }
        }
    }

    private fun updateTranslationField(
        conversationId: Uuid,
        messageId: Uuid,
        translationText: String
    ) {
        val currentConversation = service.getConversationFlow(conversationId).value
        val updatedNodes = currentConversation.messageNodes.map { node ->
            if (node.messages.any { it.id == messageId }) {
                val updatedMessages = node.messages.map { msg ->
                    if (msg.id == messageId) {
                        msg.copy(translation = translationText)
                    } else {
                        msg
                    }
                }
                node.copy(messages = updatedMessages)
            } else {
                node
            }
        }

        updateConversation(conversationId, currentConversation.copy(messageNodes = updatedNodes))
    }

    // ---- 消息操作 ----

    /**
     * Edit and delete rewrite the message tree, but a running reply writes back every message it
     * holds, so the two interleaved: a message the edit had stashed under another version is no
     * longer shown, the next chunk wrote it again and the same message id ended up twice in the
     * tree, cutting the old branch off. The reply is
     * stopped first, exactly as the Stop button does (it keeps what it wrote and its stop reason),
     * and the change then applies to the settled tree.
     */
    private suspend fun stopReplyBeforeTreeChange(conversationId: Uuid) {
        if (conversationId in service.generatingConversationIds()) {
            service.stopGeneration(conversationId)
        }
    }

    suspend fun editMessage(
        conversationId: Uuid,
        messageId: Uuid,
        parts: List<UIMessagePart>
    ) {
        if (parts.isEmptyInputMessage()) return
        stopReplyBeforeTreeChange(conversationId)

        val currentConversation = service.getConversationFlow(conversationId).value
        val settings = me.rerere.rikkahub.data.datastore.loadedSettings(service.settingsStore.settingsFlow)
        val assistant = settings.getAssistantById(currentConversation.assistantId)
            ?: settings.getCurrentAssistant()
        val processedParts = service.preprocessUserInputParts(parts, assistant)
        val role = currentConversation.getMessageNodeByMessageId(messageId)?.role ?: return
        // Rooms: an edit keeps who it was for (a whisper stays private, a reply stays a reply).
        val roomTurns = currentConversation.currentMessages.firstOrNull { it.id == messageId }
            ?.annotations?.filterIsInstance<me.rerere.ai.ui.UIMessageAnnotation.RoomTurn>().orEmpty()
        val updatedNodes = editedConversation(
            currentConversation,
            messageId,
            UIMessage(role = role, parts = processedParts, annotations = roomTurns),
        )?.messageNodes ?: return

        service.clearCompactionIfPrefixChanged(
            conversationId,
            before = currentConversation.messageNodes,
            after = updatedNodes,
            reason = "edit message",
        )
        saveConversation(conversationId, currentConversation.copy(messageNodes = updatedNodes))
    }

    suspend fun forkConversationAtMessage(
        conversationId: Uuid,
        messageId: Uuid
    ): Conversation {
        val currentConversation = service.getConversationFlow(conversationId).value
        val targetNodeIndex = currentConversation.messageNodes.indexOfFirst { node ->
            node.messages.any { it.id == messageId }
        }
        if (targetNodeIndex == -1) {
            throw NotFoundException("Message not found")
        }

        val copiedNodes = forkedNodes(currentConversation.messageNodes, targetNodeIndex) { part ->
            part.copyWithForkedFileUrl()
        }

        val forkConversation = createForkConversation(currentConversation, copiedNodes)

        saveConversation(forkConversation.id, forkConversation)
        return forkConversation
    }


    /**
     * SOTA plan 6.1 - "ask the panel": run the same prompt through up to
     * [PANEL_MAX_MODELS] configured models in parallel and return each answer (or its
     * error). Self-contained: does not touch the conversation session, the loop or any
     * persisted state - the caller renders the answers in a sheet.
     */

    /** SOTA plan 11 - one completed round of the panel thread. */

    suspend fun askPanel(prompt: String, modelIds: List<Uuid>): List<ChatService.PanelAnswer> =
        askPanel(thread = emptyList(), prompt = prompt, modelIds = modelIds)

    suspend fun askPanel(
        thread: List<ChatService.PanelTurn>,
        prompt: String,
        modelIds: List<Uuid>,
    ): List<ChatService.PanelAnswer> = coroutineScope {
        val settings = me.rerere.rikkahub.data.datastore.loadedSettings(service.settingsStore.settingsFlow)
        val bounded = prompt.take(PANEL_PROMPT_MAX_CHARS)
        val boundedThread = thread.takeLast(PANEL_THREAD_MAX_TURNS)
        modelIds.distinct().take(PANEL_MAX_MODELS).map { modelId ->
            val label = runCatching { settings.findModelById(modelId)?.displayName }.getOrNull() ?: "model"
            async(Dispatchers.IO) {
                runCatching {
                    val model = settings.findModelById(modelId) ?: error("model not found")
                    val provider = model.findProvider(settings.providers) ?: error("provider not found")
                    if (!provider.enabled) error("provider disabled")
                    val handler = service.providerManager.getProviderByType(provider)
                    val messages = panelMessagesFor(boundedThread, bounded, label)
                    val result = kotlinx.coroutines.withTimeoutOrNull(PANEL_TIMEOUT_MS) {
                        handler.generateBackgroundText(
                            source = "panel",
                            providerSetting = provider,
                            messages = messages,
                            params = backgroundTextGenerationParams(model, me.rerere.ai.core.ReasoningLevel.OFF),
                            userStarted = true,
                        )
                    } ?: error("timed out")
                    ChatService.PanelAnswer(
                        model = label,
                        text = result.message.toText().take(PANEL_ANSWER_MAX_CHARS),
                        error = null,
                    )
                }.getOrElse { t ->
                    // Closing the panel cancels the round; that is not a model's failed answer.
                    if (t is kotlinx.coroutines.CancellationException) throw t
                    ChatService.PanelAnswer(model = label, text = null, error = t.message ?: t.javaClass.simpleName)
                }
            }
        }.awaitAll()
    }

    suspend fun selectMessageNode(
        conversationId: Uuid,
        nodeId: Uuid,
        selectIndex: Int
    ) {
        val currentConversation = service.getConversationFlow(conversationId).value
        val targetNode = currentConversation.messageNodes.firstOrNull { it.id == nodeId }
            ?: throw NotFoundException("Message node not found")

        if (selectIndex !in targetNode.messages.indices) {
            throw BadRequestException("Invalid selectIndex")
        }
        // Switching while a reply streams would save the other branch under the streaming reply.
        if (conversationId in service.generatingConversationIds()) {
            throw BadRequestException("A reply is being generated")
        }

        if (targetNode.selectIndex == selectIndex) {
            return
        }

        val nodeIndex = currentConversation.messageNodes.indexOfFirst { it.id == nodeId }
        val updatedNodes = currentConversation.switchVariant(nodeIndex, selectIndex).messageNodes

        service.clearCompactionIfPrefixChanged(
            conversationId,
            before = currentConversation.messageNodes,
            after = updatedNodes,
            reason = "select branch",
        )
        saveConversation(conversationId, currentConversation.copy(messageNodes = updatedNodes))
    }

    suspend fun deleteMessage(
        conversationId: Uuid,
        messageId: Uuid,
        failIfMissing: Boolean = true,
    ) {
        stopReplyBeforeTreeChange(conversationId)
        val currentConversation = service.getConversationFlow(conversationId).value
        val updatedConversation = conversationAfterMessageDelete(currentConversation, messageId)

        if (updatedConversation == null) {
            if (failIfMissing) {
                throw NotFoundException("Message not found")
            }
            return
        }

        service.clearCompactionIfPrefixChanged(
            conversationId,
            before = currentConversation.messageNodes,
            after = updatedConversation.messageNodes,
            reason = "delete message",
        )
        saveConversation(conversationId, updatedConversation)
    }

    suspend fun deleteMessage(
        conversationId: Uuid,
        message: UIMessage,
    ) {
        deleteMessage(conversationId, message.id, failIfMissing = false)
    }

    private fun UIMessagePart.copyWithForkedFileUrl(): UIMessagePart {
        fun copyLocalFileIfNeeded(url: String): String = forkedFileUrl(url, service.context.filesDir) { local ->
            service.filesManager.createChatFilesByContents(listOf(local.toUri())).firstOrNull()?.toString()
        }

        return when (this) {
            is UIMessagePart.Image -> copy(url = copyLocalFileIfNeeded(url))
            is UIMessagePart.Document -> copy(url = copyLocalFileIfNeeded(url))
            is UIMessagePart.Video -> copy(url = copyLocalFileIfNeeded(url))
            is UIMessagePart.Audio -> copy(url = copyLocalFileIfNeeded(url))
            else -> this
        }
    }

    fun clearTranslationField(conversationId: Uuid, messageId: Uuid) {
        val currentConversation = service.getConversationFlow(conversationId).value
        val updatedNodes = currentConversation.messageNodes.map { node ->
            if (node.messages.any { it.id == messageId }) {
                val updatedMessages = node.messages.map { msg ->
                    if (msg.id == messageId) {
                        msg.copy(translation = null)
                    } else {
                        msg
                    }
                }
                node.copy(messages = updatedMessages)
            } else {
                node
            }
        }

        updateConversation(conversationId, currentConversation.copy(messageNodes = updatedNodes))
    }
}

/**
 * The nodes up to [targetIndex], copied for a fork: fresh ids, parts through [copyPart]. A fork
 * is the chat as shown, so the versions not shown stay behind.
 */
internal fun forkedNodes(
    nodes: List<MessageNode>,
    targetIndex: Int,
    copyPart: (UIMessagePart) -> UIMessagePart,
): List<MessageNode> = nodes.subList(0, targetIndex + 1).map { node ->
    node.copy(
        id = Uuid.random(),
        messages = node.messages.map { message -> message.copy(parts = message.parts.map(copyPart)) },
        branches = emptyMap(),
        branched = false,
    )
}

/** [conversation] without message [messageId]; null when it holds no such message. */
internal fun conversationAfterMessageDelete(conversation: Conversation, messageId: Uuid): Conversation? {
    val targetNodeIndex = conversation.messageNodes.indexOfFirst { node ->
        node.messages.any { it.id == messageId }
    }
    if (targetNodeIndex == -1) {
        return null
    }

    val target = conversation.messageNodes[targetNodeIndex]
    if (target.branched && target.messages.size > 1) {
        return conversation.withVersionDeleted(targetNodeIndex, messageId)
    }

    val updatedNodes = conversation.messageNodes.mapIndexedNotNull { index, node ->
        if (index != targetNodeIndex) {
            return@mapIndexedNotNull node
        }

        val nextMessages = node.messages.filterNot { it.id == messageId }
        if (nextMessages.isEmpty()) {
            return@mapIndexedNotNull null
        }

        val nextSelectIndex = node.selectIndex.coerceAtMost(nextMessages.lastIndex)
        node.copy(
            messages = nextMessages,
            selectIndex = nextSelectIndex,
        )
    }

    return conversation.copy(messageNodes = updatedNodes)
}

/**
 * A version of a branched node goes with its own later messages. Deleting a version not shown
 * drops its stash; deleting the shown one drops the later messages on screen and shows the
 * version before it with its own.
 */
private fun Conversation.withVersionDeleted(nodeIndex: Int, messageId: Uuid): Conversation {
    val node = messageNodes[nodeIndex]
    val deletedIndex = node.messages.indexOfFirst { it.id == messageId }
    val shownId = node.currentMessage.id
    val remaining = node.messages.filterNot { it.id == messageId }
    if (shownId != messageId) {
        val kept = node.copy(
            messages = remaining,
            selectIndex = remaining.indexOfFirst { it.id == shownId },
            branches = node.branches - messageId,
        )
        return copy(messageNodes = messageNodes.toMutableList().also { it[nodeIndex] = kept })
    }
    val newSelect = (deletedIndex - 1).coerceIn(0, remaining.lastIndex)
    val newShownId = remaining[newSelect].id
    val kept = node.copy(
        messages = remaining,
        selectIndex = newSelect,
        branches = node.branches - messageId - newShownId,
    )
    return copy(messageNodes = messageNodes.take(nodeIndex) + kept + node.branches[newShownId].orEmpty())
}

/** [conversation] with [newMessage] as the edited version of message [messageId]; null when missing. */
internal fun editedConversation(conversation: Conversation, messageId: Uuid, newMessage: UIMessage): Conversation? {
    val index = conversation.messageNodes.indexOfFirst { node -> node.messages.any { it.id == messageId } }
    if (index < 0) return null
    val node = conversation.messageNodes[index]
    // A reworded question starts a new version with its own answers; the old wording keeps
    // what followed it. A corrected reply is the same turn, so the later messages stay shown.
    if (node.role == MessageRole.USER) return conversation.addVariant(index, newMessage)
    val grown = node.copy(messages = node.messages + newMessage, selectIndex = node.messages.size)
    return conversation.copy(messageNodes = conversation.messageNodes.toMutableList().also { it[index] = grown })
}

/** What regenerating at a user message saves first, and the range of messages the new answer follows. */
internal data class UserRegenerate(val conversation: Conversation, val messageRange: IntRange?)

/**
 * Regenerating at a user message never deletes what followed. A reply after it gets a new
 * version (the old reply keeps its later messages); anything else after it stays with the
 * question's current version while a copy of the question, answered afresh, is shown.
 */
internal fun prepareUserRegenerate(conversation: Conversation, indexAt: Int, message: UIMessage): UserRegenerate {
    val next = conversation.messageNodes.getOrNull(indexAt + 1) ?: return UserRegenerate(conversation, null)
    if (next.role == MessageRole.ASSISTANT) {
        return UserRegenerate(conversation.markBranched(indexAt + 1), 0..indexAt)
    }
    return UserRegenerate(conversation.addVariant(indexAt, message.copy(id = Uuid.random())), null)
}
