package me.rerere.rikkahub.ui.pages.chat

import android.app.Application
import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.rikkahub.service.PANEL_MAX_MODELS
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.updateRoomMessage
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.isEmptyInputMessage
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.chat.ChatDraftStore
import me.rerere.rikkahub.data.chat.DRAFT_SAVE_DEBOUNCE_MS
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.datastore.getCurrentChatModel
import me.rerere.rikkahub.data.datastore.forConversation
import me.rerere.rikkahub.data.datastore.withoutConversationModel
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.NodeFavoriteTarget
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.FavoriteRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.service.ChatError
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.chat.WebCompanionTurns
import me.rerere.rikkahub.service.visibleErrorsFor
import me.rerere.rikkahub.ui.hooks.writeStringPreference
import me.rerere.rikkahub.ui.hooks.ChatInputState
import me.rerere.rikkahub.utils.UiState
import me.rerere.rikkahub.utils.UpdateChecker
import java.util.Locale
import kotlin.uuid.Uuid
import me.rerere.rikkahub.room.RoomMode
import me.rerere.rikkahub.room.RoomScheduler
import android.util.Log

private const val TAG = "ChatVM"

/**
 * SOTA round - parts for an edit-image chat turn: the image as an attachment plus the
 * instruction asking the model to run edit_image on it. Pure so the contract is testable.
 */
/**
 * Regenerates [conversation]'s title. The drawer calls this for any chat in the list; it used to
 * pass the open chat's id, so the open chat got a title written from the other chat's messages.
 */
internal suspend fun regenerateTitle(
    conversation: Conversation,
    force: Boolean,
    load: suspend (Uuid) -> Conversation?,
    generate: suspend (Uuid, Conversation, Boolean) -> Unit,
) {
    val full = load(conversation.id) ?: return
    generate(conversation.id, full, force)
}

/** A fork that throws (the message is gone, the database refused) used to crash the app from the tap's coroutine. */
internal suspend fun forkOrFailure(fork: suspend () -> Conversation): Result<Conversation> = try {
    Result.success(fork())
} catch (e: kotlinx.coroutines.CancellationException) {
    throw e
} catch (e: Exception) {
    android.util.Log.w("ChatVM", "fork failed", e)
    Result.failure(e)
}

internal fun buildImageEditParts(imageUrl: String, prompt: String): List<UIMessagePart> = listOf(
    UIMessagePart.Image(url = imageUrl),
    UIMessagePart.Text("Edit the attached image with the edit_image tool. Instruction: $prompt"),
)


// The undo window after a message deletion.
private const val DELETE_UNDO_WINDOW_MS = 6_000L

/** When the chat was last read, if a reply finished after that (the "N new" line); else null. */
internal fun unreadSince(marks: me.rerere.rikkahub.data.db.dao.ConversationReadMarks?): Long? =
    marks?.takeIf { it.replyDoneAt > it.lastReadAt }?.lastReadAt

class ChatVM(
    id: String,
    private val context: Application,
    private val settingsStore: SettingsStore,
    private val conversationRepo: ConversationRepository,
    private val chatService: ChatService,
    val updateChecker: UpdateChecker,
    private val filesManager: FilesManager,
    private val favoriteRepository: FavoriteRepository,
    private val memoryRepository: MemoryRepository,
    private val draftStore: ChatDraftStore,
    private val roomSeen: me.rerere.rikkahub.data.chat.RoomSeenStore,
    private val readingSpots: me.rerere.rikkahub.data.chat.ReadingSpotStore,
    savedStateHandle: androidx.lifecycle.SavedStateHandle,
) : ViewModel() {
    private val _conversationId: Uuid = Uuid.parse(id)
    private val routeArgs = RouteArgsOnce(savedStateHandle)

    /** True once per chat screen: the text and files it was opened with go into the input then only. */
    fun claimRouteArgs(): Boolean = routeArgs.claim()
    val conversation: StateFlow<Conversation> = chatService.getConversationFlow(_conversationId)

    /** True once the chat's saved messages were read; the empty-chat greeting waits for it. */
    val conversationLoaded: StateFlow<Boolean> = chatService.getConversationLoadedFlow(_conversationId)

    /** U6 - when this chat was last read, if replies came after it (the "N new" line); read as it opens. */
    var unreadSinceMs by mutableStateOf<Long?>(null)
        private set

    /** True once [unreadSinceMs] and [openingSpot] are known, so the first scroll can wait for them. */
    var unreadKnown by mutableStateOf(false)
        private set

    /** Where this chat was left reading, read as the chat opens (null: never left mid-chat). */
    var openingSpot by mutableStateOf<me.rerere.rikkahub.data.chat.ReadingSpot?>(null)
        private set

    /**
     * The read marks and the reading spot, read as soon as the chat's screen is made, so the list
     * can open at its place in the frame the messages arrive (they used to be read after the
     * screen showed, and the chat drew its oldest messages first, then jumped).
     */
    private val openingMarks: Job = viewModelScope.launch(Dispatchers.IO) {
        val marks = runCatching { conversationRepo.readMarks(_conversationId) }
            .onFailure { android.util.Log.w("ChatVM", "read marks unreadable", it) }
            .getOrNull()
        val spot = runCatching { readingSpots.get(_conversationId.toString()) }
            .onFailure { android.util.Log.w("ChatVM", "reading spot unreadable", it) }
            .getOrNull()
        kotlinx.coroutines.withContext(Dispatchers.Main) {
            unreadSinceMs = unreadSince(marks)
            openingSpot = spot
            unreadKnown = true
        }
    }

    /** C4 - this visit to the room: where its seen mark stood when he came back ("Since you left"). */
    var roomCatchUp by mutableStateOf<me.rerere.rikkahub.room.RoomCatchUpVisit?>(null)
        private set

    // The view model owns the visits, so a chat screen made again cannot restart them.
    private val roomVisits = me.rerere.rikkahub.room.RoomSeenVisits(_conversationId, roomSeen)
    private var roomSeeing: Job? = null

    /**
     * C4 - the room comes on screen (a new visit) or leaves it. While it shows, the seen mark follows
     * the newest message shown (a reply counts from its finish); as it leaves, the mark moves once
     * more. Plain chats and asides keep none.
     */
    private fun seeRoom(onScreen: Boolean) {
        roomSeeing?.cancel()
        if (onScreen) {
            roomVisits.begin()
            roomSeeing = viewModelScope.launch {
                combine(conversation, conversationLoaded) { room, loaded -> room.takeIf { loaded && it.keepsSeenMark() } }
                    .filterNotNull()
                    .map { room -> room.newestShownMs() to me.rerere.rikkahub.room.RoomSeen.newestMs(room.currentMessages) }
                    .distinctUntilChanged()
                    // One pass over the messages per streamed chunk: off the main thread.
                    .flowOn(Dispatchers.Default)
                    .collect { (shown, newest) -> roomCatchUp = roomVisits.see(shown, newest) }
            }
        } else {
            val room = conversation.value
            if (conversationLoaded.value && room.keepsSeenMark()) roomVisits.leave(room.newestShownMs())
        }
    }

    /** Tapped or scrolled away: the card stays gone until a later visit brings something new. */
    fun dismissCatchUp() {
        roomCatchUp = roomVisits.dismiss()
    }

    /**
     * C4 - in a room, what he types here is his own: once saved it is never news on its card (a
     * message queued behind a round can land after he left). Null outside rooms.
     */
    private fun typedHereTicket(): me.rerere.rikkahub.service.TurnTicket? {
        if (!conversation.value.keepsSeenMark()) return null
        val ticket = me.rerere.rikkahub.service.TurnTicket()
        val seen = roomSeen
        val room = _conversationId
        ticket.saved.invokeOnCompletion { cause ->
            if (cause == null) ticket.userMessageId?.let { seen.typed(room, it) }
        }
        return ticket
    }

    /** This chat is on screen or not; opening it clears its unread dot. */
    fun setOnScreen(onScreen: Boolean) {
        chatService.setConversationOnScreen(_conversationId, onScreen)
        seeRoom(onScreen)
        if (onScreen) {
            viewModelScope.launch(Dispatchers.IO) {
                // The "N new" line is read from the marks before this visit clears them.
                openingMarks.join()
                runCatching { conversationRepo.markRead(_conversationId) }
                    .onFailure { android.util.Log.w("ChatVM", "read mark failed", it) }
            }
        }
    }
    var chatListInitialized by mutableStateOf(false) // 聊天列表是否已经滚动到底部

    // 聊天输入状态 - 保存在 ViewModel 中避免 TransactionTooLargeException
    val inputState = ChatInputState()

    val voiceSession = VoiceSessionController(viewModelScope, context::getString) {
        chatService.enqueueVoiceMessage(_conversationId, it)
    }

    // 异步任务 (从ChatService获取，响应式)
    val conversationJob: StateFlow<Job?> =
        chatService
            .getGenerationJobStateFlow(_conversationId)
            .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val processingStatus: StateFlow<String?> =
        chatService
            .getProcessingStatusFlow(_conversationId)

    val conversationJobs = chatService
        .getConversationJobs()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    /** U1 - chats whose reply waits on the owner (the header orb and the drawer rings). */
    val waitingOnOwner = chatService.waitingOnOwner

    /** The session this screen holds; let go in onCleared only while it is still the chat's. */
    private val sessionRef: me.rerere.rikkahub.service.ConversationSession

    init {
        // 添加对话引用
        sessionRef = chatService.addConversationReference(_conversationId)

        // 初始化对话
        viewModelScope.launch {
            chatService.initializeConversation(_conversationId, selectAssistant = true, restoreQueuedInput = true)
        }

        // Draft round — restore unsent text, then persist it with a debounce. An
        // edit-in-progress buffer is deliberately not drafted: without its editing state
        // it would resurface as a fresh, sendable message.
        observeDraft()

        // 记住对话ID, 方便下次启动恢复
        context.writeStringPreference("lastConversationId", _conversationId.toString())
    }

    @OptIn(FlowPreview::class)
    private fun observeDraft() {
        viewModelScope.launch {
            // Incognito composers never read or write the draft store.
            if (!conversation.value.isEphemeral) {
            draftStore.getDraft(_conversationId.toString())?.let { draft ->
                if (inputState.isEmpty()) {
                    inputState.setMessageText(draft.text)
                    inputState.messageContent = me.rerere.rikkahub.data.chat.decodeDraftParts(draft.parts)
                    // No "Draft restored" toast: the text is in the composer, where he left it, and
                    // the toast greeted him on every open of a chat he had left a draft in.
                }
            }
            }
            snapshotFlow { inputState.textContent.text.toString() to inputState.messageContent }
                .debounce(DRAFT_SAVE_DEBOUNCE_MS)
                .collect { (text, parts) ->
                    if (!inputState.isEditing() && !conversation.value.isEphemeral) {
                draftStore.save(_conversationId.toString(), text, parts)
            }
                }
        }
    }

    /** Saves the draft now (the app is leaving the screen): the typing pause may not have come yet. */
    fun flushDraft() {
        if (inputState.isEditing() || conversation.value.isEphemeral) return
        val text = inputState.textContent.text.toString()
        val parts = inputState.messageContent
        CoroutineScope(Dispatchers.IO).launch {
            runCatching { draftStore.save(_conversationId.toString(), text, parts) }
                .onFailure { android.util.Log.w("ChatVM", "draft save failed", it) }
        }
    }

    override fun onCleared() {
        voiceSession.stop()
        // Draft round — final best-effort flush outside viewModelScope (about to cancel);
        // the debounced writer covers the common path, this narrows the tail.
        if (!inputState.isEditing()) {
            val text = inputState.textContent.text.toString()
            val parts = inputState.messageContent
            CoroutineScope(Dispatchers.IO).launch {
                // No draft flush for incognito conversations.
                if (!conversation.value.isEphemeral) {
                    runCatching { draftStore.save(_conversationId.toString(), text, parts) }
                .onFailure { android.util.Log.w("ChatVM", "draft save failed", it) }
                }
            }
        }
        // 移除对话引用 (a deleted chat's session is gone; a newer one for its id is not ours)
        chatService.releaseConversationReference(sessionRef)
    }

    // 用户设置
    val settings: StateFlow<Settings> =
        settingsStore.settingsFlow.stateIn(viewModelScope, SharingStarted.Eagerly, Settings.dummy())

    // 网络搜索(每个助手独立)
    val enableWebSearch = settings.map {
        it.getCurrentAssistant().enableWebSearch
    }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    // 当前模型
    val currentChatModel = combine(settings, conversation) { settings, conversation ->
        settings.forConversation(conversation.chatModelId).getCurrentChatModel()
    }.stateIn(viewModelScope, SharingStarted.Lazily, null)

    // 错误状态
    // Scope the error surface to the OPEN conversation (plus app-level
    // errors with no conversation): a failed turn in another chat used to surface here.
    val errors: StateFlow<List<ChatError>> = chatService.errors
        .map { list -> visibleErrorsFor(list, _conversationId) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    fun dismissError(id: Uuid) = chatService.dismissError(id)

    fun clearAllErrors() = chatService.clearErrors(_conversationId)

    val messageQueue = chatService.getMessageQueueFlow(_conversationId)

    fun removeQueuedMessage(id: Uuid) = chatService.removeQueuedMessage(_conversationId, id)

    fun beginEditQueuedMessage(id: Uuid) = chatService.beginEditQueuedMessage(_conversationId, id)

    fun finishEditQueuedMessage(id: Uuid, parts: List<UIMessagePart>?) =
        chatService.finishEditQueuedMessage(_conversationId, id, parts)

    fun resumeMessageQueue() = chatService.resumeMessageQueue(_conversationId)

    // 生成完成
    val generationDoneFlow: kotlinx.coroutines.flow.Flow<Uuid> = chatService.generationDoneFlow

    // MCP管理器
    val mcpManager = chatService.mcpManager

    // 更新设置
    fun updateSettings(newSettings: Settings): Job {
        return viewModelScope.launch {
            val oldSettings = settings.value
            // 检查用户头像是否有变化，如果有则删除旧头像
            checkUserAvatarDelete(oldSettings, newSettings)
            // The chat screen edits a view where this chat's model stands in for the default.
            settingsStore.update(newSettings.withoutConversationModel(oldSettings, conversation.value.chatModelId))
        }
    }

    /**
     * Applies [transform] to the latest stored settings. A whole snapshot from the screen can be
     * older than a change made elsewhere meanwhile (a chat locked, an assistant added) and would
     * write it back.
     */
    fun updateSettings(transform: (Settings) -> Settings): Job = viewModelScope.launch {
        settingsStore.update(transform)
    }

    // 检查用户头像删除
    private fun checkUserAvatarDelete(oldSettings: Settings, newSettings: Settings) {
        val oldAvatar = oldSettings.displaySetting.userAvatar
        val newAvatar = newSettings.displaySetting.userAvatar

        if (oldAvatar is Avatar.Image && oldAvatar != newAvatar) {
            filesManager.deleteChatFiles(listOf(oldAvatar.url.toUri()))
        }
    }

    /** The picker sets THIS chat's model (the assistant's default is set on its own page). */
    fun setChatModel(model: Model) {
        chatService.updateConversationState(_conversationId) { it.copy(chatModelId = model.id) }
        viewModelScope.launch {
            runCatching { chatService.saveLiveState(_conversationId) }
                .onFailure { Log.w("ChatVM", "chat model did not persist yet", it) }
        }
    }

    // Update checker
    val updateState = settingsStore.settingsFlow
        .map { settings ->
            !settings.init &&
                settings.displaySetting.updateCheckDisabledUntilEpochMillis <= System.currentTimeMillis()
        }
        .distinctUntilChanged()
        .flatMapLatest { enabled ->
            if (enabled) updateChecker.updateState else flowOf(UiState.Loading)
        }
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(stopTimeoutMillis = 5_000),
            UiState.Loading,
        )

    /**
     * 处理消息发送
     *
     * @param content 消息内容
     * @param answer 是否触发消息生成，如果为false，则仅添加消息到消息列表中
     */
    /**
     * E1 - a note typed while a reply is running goes into that task (read at its next step, or
     * as the answer to a step waiting for approval); with nothing running it is sent as usual.
     */
    fun handleSteer(content: List<UIMessagePart>) {
        if (content.isEmptyInputMessage()) return
        val text = content.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
        val onlyText = content.all { it is UIMessagePart.Text }
        if (onlyText && chatService.steer(_conversationId, text)) return
        handleMessageSend(content)
    }

    fun handleMessageSend(
        content: List<UIMessagePart>,
        answer: Boolean = true,
        replyTo: Uuid? = null,
        whisper: Boolean = false,
        hearOut: Boolean = false,
        replyToMessage: Uuid? = null,
    ) {
        if (content.isEmptyInputMessage()) return

        val depth = _researchDepth.value.takeIf { answer }
        chatService.sendMessage(
            _conversationId, content, answer, researchDepth = depth, replyTo = replyTo, whisper = whisper, hearOut = hearOut,
            ticket = typedHereTicket(), replyToMessage = replyToMessage, ownerTyped = true,
        )
        if (depth != null) _researchDepth.value = null
    }

    // Research upgrade R3.1 - Research / Deep apply to the next message sent, then the composer
    // returns to plain search (a follow-up should not start another long run).
    private val _researchDepth = MutableStateFlow<String?>(null)
    val researchDepth: StateFlow<String?> = _researchDepth

    fun setResearchDepth(depth: String?) {
        _researchDepth.value = depth
    }

    /** Retry after an error card: a new version of the last reply, or an answer to the last question. */
    fun retryLastTurn(modelOverrideId: Uuid? = null) {
        // Rooms: an aside's line posted since is not the turn that failed.
        val last = conversation.value.currentMessages.lastOrNull { !me.rerere.rikkahub.room.RoomAside.isLine(it) } ?: return
        regenerateAtMessage(last, modelOverrideId = modelOverrideId)
    }

    /** The assistant's next backup model after the one this chat uses, or null when it has none. */
    fun nextFallbackModelId(): Uuid? {
        val settings = settingsStore.settingsFlow.value.forConversation(conversation.value.chatModelId)
        val assistant = settings.getCurrentAssistant()
        val current = settings.getCurrentChatModel()?.id
        return me.rerere.rikkahub.service.buildFailoverChain(settings, assistant, current).firstOrNull { it != current }
    }

    /** Continue the chat's last reply in place. */
    fun continueLastReply() {
        val last = conversation.value.currentMessages.lastOrNull() ?: return
        // His tap in the app: YOLO reaches this chat's turns again (WebCompanionTurns).
        WebCompanionTurns.clear(_conversationId)
        chatService.continueAtMessage(_conversationId, last)
    }

    fun handleMessageEdit(parts: List<UIMessagePart>, messageId: Uuid) {
        if (parts.isEmptyInputMessage()) return
        WebCompanionTurns.clear(_conversationId)

        val editsReply = conversation.value.getMessageNodeByMessageId(messageId)
            ?.currentMessage?.role == MessageRole.ASSISTANT
        // SOTA plan 4.3 - editing and resending replaces the old answer; keep the diff offer.
        if (!editsReply) captureRegenDiff(lastAssistantText(conversation.value))
        viewModelScope.launch {
            chatService.editMessage(_conversationId, messageId, parts)
            // Correcting a reply is the whole edit: regenerating it threw the correction away.
            if (editsReply) return@launch
            // The edit only adds a sibling variant. Without this the
            // turn stopped there: the old answer stayed downstream and no reply was ever
            // generated for the edited text. Regenerate from the variant the edit selected.
            val edited = conversation.value
                .getMessageNodeByMessageId(messageId)
                ?.currentMessage
                ?: return@launch
            chatService.regenerateAtMessage(_conversationId, edited)
        }
    }

    fun handleCompressContext(additionalPrompt: String, targetTokens: Int, keepRecentMessages: Int): Deferred<Result<Unit>> {
        return chatService.compressConversationAsync(
            conversationId = _conversationId,
            conversation = conversation.value,
            additionalPrompt = additionalPrompt,
            targetTokens = targetTokens,
            keepRecentMessages = keepRecentMessages,
        )
    }

    suspend fun forkMessage(message: UIMessage): Result<Conversation> =
        forkOrFailure { chatService.forkConversationAtMessage(_conversationId, message.id) }

    /** One-tap undo window after a message deletion (replaces the
     *  confirm-every-time dialog: deletion stays one tap, the window is the safety net). */
    data class DeleteUndo(val snapshot: Conversation, val expiresAtMs: Long)

    private val _deleteUndo = MutableStateFlow<DeleteUndo?>(null)
    val deleteUndo: StateFlow<DeleteUndo?> = _deleteUndo

    fun deleteMessage(message: UIMessage) {
        viewModelScope.launch {
            val snapshot = conversation.value
            chatService.deleteMessage(_conversationId, message)
            _deleteUndo.value = DeleteUndo(
                snapshot = snapshot,
                expiresAtMs = System.currentTimeMillis() + DELETE_UNDO_WINDOW_MS,
            )
        }
        // Separate (not nested) cleanup: an expired window clears itself; a newer deletion
        // pushed the expiry forward, so the old timer leaves the newer one alone.
        viewModelScope.launch {
            kotlinx.coroutines.delay(DELETE_UNDO_WINDOW_MS)
            val undo = _deleteUndo.value
            if (undo != null && System.currentTimeMillis() >= undo.expiresAtMs) {
                _deleteUndo.value = null
            }
        }
    }

    fun undoDelete() {
        val undo = _deleteUndo.value ?: return
        _deleteUndo.value = null
        viewModelScope.launch {
            runCatching { chatService.restoreConversation(undo.snapshot) }
                .onFailure { android.util.Log.w("ChatVM", "undo delete failed", it) }
        }
    }

    fun dismissDeleteUndo() {
        _deleteUndo.value = null
    }


    /** SOTA plan 4.3 - session-scoped diff between a regenerated answer and its predecessor. */
    val regenDiff = MutableStateFlow<RegenDiff?>(null)

    /** SOTA plan 6.1 - "ask the panel" state (null = sheet hidden). */
    data class PanelState(
        val loading: Boolean,
        val prompt: String,
        val answers: List<ChatService.PanelAnswer>,
        val turns: List<ChatService.PanelTurn> = emptyList(),
        /** The models the owner picked on the confirm sheet; follow-ups ask the same ones. */
        val modelIds: List<Uuid> = emptyList(),
    )

    val panelState = MutableStateFlow<PanelState?>(null)
    private val panelSession = PanelSession(viewModelScope, panelState)

    fun dismissPanel() {
        panelSession.dismiss()
    }

    /** What the confirm sheet offers before the panel runs (each model costs one reply). */
    data class PanelChoices(val prompt: String, val models: List<Model>, val picked: Set<Uuid>)

    val panelChoices = MutableStateFlow<PanelChoices?>(null)

    /** Opens the confirm sheet for [prompt]: every chat model, the usual three ticked. */
    fun preparePanel(prompt: String) {
        if (prompt.isBlank()) return
        viewModelScope.launch {
            val settings = settingsStore.settingsFlow.first().forConversation(conversation.value.chatModelId)
            val models = settings.providers.filter { it.enabled }
                .flatMap { provider -> provider.models.filter { it.type == ModelType.CHAT } }
                .distinctBy { it.id }
            panelChoices.value = PanelChoices(prompt, models, panelModelPicks(settings).toSet())
        }
    }

    fun dismissPanelChoices() {
        panelChoices.value = null
    }

    /** Ask the panel: the [modelIds] picked on the confirm sheet answer [prompt] in parallel. */
    fun askPanel(prompt: String, modelIds: List<Uuid>) {
        if (prompt.isBlank() || modelIds.isEmpty()) return
        panelChoices.value = null
        panelSession.start(
            loading = PanelState(loading = true, prompt = prompt, answers = emptyList(), modelIds = modelIds),
            work = { chatService.askPanel(prompt, modelIds) },
            failed = { PanelState(loading = false, prompt = prompt, answers = emptyList(), modelIds = modelIds) },
        ) { answers ->
            PanelState(
                loading = false,
                prompt = prompt,
                answers = answers,
                turns = listOf(ChatService.PanelTurn(prompt, answers)),
                modelIds = modelIds,
            )
        }
    }

    /** SOTA 11 - follow-up: the thread rides along; each model keeps its own answers. */
    fun panelFollowUp(prompt: String) {
        val current = panelState.value ?: return
        if (current.loading || prompt.isBlank()) return
        // The follow-up asks the same models that answered the first round.
        val modelIds = current.modelIds
        panelSession.start(
            loading = current.copy(loading = true, prompt = prompt),
            work = { chatService.askPanel(thread = current.turns, prompt = prompt, modelIds = modelIds) },
            failed = { current.copy(loading = false, prompt = prompt, answers = emptyList()) },
        ) { answers ->
            current.copy(
                loading = false,
                prompt = prompt,
                answers = answers,
                turns = current.turns + ChatService.PanelTurn(prompt, answers),
            )
        }
    }

    /** The usual picks: this chat's model plus the first chat model of up to two other enabled providers. */
    private fun panelModelPicks(settings: Settings): List<Uuid> {
        val picks = mutableListOf<Uuid>()
        settings.getCurrentChatModel()?.id?.let(picks::add)
        settings.providers
            .filter { it.enabled }
            .forEach { provider ->
                provider.models.firstOrNull { it.type == ModelType.CHAT }?.id?.let { id -> if (id !in picks) picks.add(id) }
            }
        return picks.take(PANEL_MAX_MODELS)
    }

    fun dismissRegenDiff() {
        regenDiff.value = null
    }

    /**
     * SOTA plan 4.3 - start (or replace) the session diff for [previous], resolved when the
     * next generation job in this conversation finishes. Bounded: if the service bailed
     * (stale node / blocked edit) no job ever starts, and the pending diff expires rather
     * than pairing a much later, unrelated answer.
     */
    private fun captureRegenDiff(previous: String?) {
        if (previous == null) return
        regenDiff.value = RegenDiff(previousText = previous, newText = null)
        viewModelScope.launch {
            // Wait for a NEW job. first() could take a still-running
            // previous job, so the diff then compared the old answer with itself.
            val baseline = conversationJob.value
            val finished = kotlinx.coroutines.withTimeoutOrNull(5 * 60_000L) {
                conversationJob.filterNotNull().first { it !== baseline }.join()
            }
            regenDiff.value = if (finished != null) {
                regenDiff.value?.copy(newText = lastAssistantText(conversation.value))
            } else {
                null
            }
        }
    }

    fun regenerateAtMessage(
        message: UIMessage,
        regenerateAssistantMsg: Boolean = true,
        modelOverrideId: Uuid? = null,
    ) {
        // Capture the answer being replaced BEFORE the rewind drops it, then compare once
        // the new generation finishes. Session-scoped by design: no writes on the rewind
        // path (the rewind/replay code is the hottest surface in this service).
        val previous = if (message.role == MessageRole.ASSISTANT) {
            message.parts.filterIsInstance<UIMessagePart.Text>()
                .joinToString("\n") { it.text }
                .takeIf { it.isNotBlank() }
        } else {
            lastAssistantText(conversation.value)
        }
        captureRegenDiff(previous)
        WebCompanionTurns.clear(_conversationId)
        chatService.regenerateAtMessage(_conversationId, message, regenerateAssistantMsg, modelOverrideId)
    }

    /** His decision on a card, applied when the call still waits; false: it was already handled. */
    suspend fun answerToolApproval(
        toolCallId: String,
        approved: Boolean,
        reason: String,
        scope: me.rerere.rikkahub.service.ChatService.ApprovalScope,
        toolName: String?,
    ): Boolean = chatService.answerToolApproval(
        conversationId = _conversationId,
        toolCallId = toolCallId,
        approved = approved,
        reason = reason,
        scope = scope,
        toolName = toolName,
    )

    /** His ask_user answer when the question still waits; false: it was already answered. */
    suspend fun answerToolQuestion(
        toolCallId: String,
        answer: String,
    ): Boolean = chatService.answerToolApproval(_conversationId, toolCallId, approved = true, answer = answer)

    suspend fun rerunTool(toolCallId: String): me.rerere.rikkahub.service.ChatService.RerunToolResult =
        chatService.rerunTool(_conversationId, toolCallId)

    /** His "I trust this chat": outside text read in it so far no longer makes risky actions ask. */
    fun trustOutsideText() {
        viewModelScope.launch { chatService.trustOutsideText(_conversationId) }
    }

    fun stopGeneration() {
        viewModelScope.launch {
            chatService.stopGeneration(_conversationId)
        }
    }

    fun saveConversationAsync() {
        viewModelScope.launch {
            chatService.saveLiveState(_conversationId)
        }
    }

    fun updatePinnedStatus(conversation: Conversation) {
        viewModelScope.launch {
            // Sync the live session with the pin (mirrors
            // moveConversationToFolder): the bare repo toggle left the in-memory copy
            // stale, so a later whole-object save could revert the pin.
            val currentPinned = chatService.peekConversationState(conversation.id)?.isPinned
                ?: conversation.isPinned
            chatService.setConversationPinned(conversation.id, !currentPinned)
        }
    }

    fun moveConversationToAssistant(conversation: Conversation, targetAssistantId: Uuid) {
        viewModelScope.launch {
            val conversationFull = conversationRepo.getConversationById(conversation.id) ?: return@launch
            // Folders are per-assistant groupings; after switching assistant the old folder is
            // not visible under the new one, so clear the assignment to avoid losing the chat.
            val updatedConversation = conversationFull.copy(
                assistantId = targetAssistantId,
                folderId = null,
            )
            // Drop any "Allow for this chat" grants the user gave the previous assistant.
            // The grants apply to a tool surface the new assistant may use very differently
            // (different prompt, different tool list), and the user authorised them under
            // the old persona's behaviour, not this one's. Persistent "Always Allow" grants
            // stay (they were granted globally) but ChatScope is reset.
            me.rerere.rikkahub.data.ai.tools.ToolApprovalAllowList.clearChat(conversation.id)
            if (conversation.id == _conversationId) {
                chatService.saveConversation(_conversationId, updatedConversation)
                settingsStore.updateAssistant(targetAssistantId)
            } else if (!chatService.saveIfSessionTracked(conversation.id, updatedConversation)) {
                // Phase 8.4 - when this conversation still has a live session (e.g. a
                // background generation), a DB-only write is reverted by the next stream
                // snapshot taken from the session's stale copy. Route through the
                // session-aware save; with no session the direct repo write is safe.
                conversationRepo.updateConversation(updatedConversation)
            }
        }
    }

    fun translateMessage(message: UIMessage, targetLanguage: Locale) {
        chatService.translateMessage(_conversationId, message, targetLanguage)
    }

    fun generateTitle(conversation: Conversation, force: Boolean = false) {
        viewModelScope.launch {
            regenerateTitle(conversation, force, { conversationRepo.getConversationById(it) }) { id, full, f ->
                chatService.generateTitle(id, full, f)
            }
        }
    }

    /**
     * Shows another branch of a message. The arrows used to write the node straight into the chat,
     * skipping the service: a compaction summary of the old branch stayed in place.
     */
    fun selectBranch(nodeId: Uuid, index: Int) {
        viewModelScope.launch {
            try {
                chatService.selectMessageNode(_conversationId, nodeId, index)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("ChatVM", "branch switch refused", e)
            }
        }
    }

    fun clearTranslationField(messageId: Uuid) {
        chatService.clearTranslationField(_conversationId, messageId)
    }

    fun updateConversation(newConversation: Conversation) {
        chatService.updateConversationState(_conversationId) {
            newConversation
        }
    }

    /** 4.3 remainder - per-chat wallpaper (null = inherit the assistant background). */
    fun setWallpaper(wallpaper: String?) {
        // Persist: updateConversation only mutates the in-memory session,
        // and the 5 s idle eviction reloads the row from the DB - the wallpaper silently
        // reverted (the sibling memory toggle hits the same trap and saves; this one
        // never did).
        updateConversation(conversation.value.copy(wallpaper = wallpaper))
        saveConversationAsync()
    }

    /**
     * SOTA round - remember a chat message: stores the message text into the memory pool the
     * assistant actually recalls from (global pool when useGlobalMemory, else its own), with
     * this conversation recorded as provenance.
     */
    fun rememberMessage(message: UIMessage, onDone: (Boolean) -> Unit) {
        val text = message.toText().trim()
        if (text.isBlank()) return
        viewModelScope.launch {
            val currentConversation = conversation.value
            val settings = settingsStore.settingsFlow.value
            val assistant = settings.getAssistantById(currentConversation.assistantId)
                ?: settings.getCurrentAssistant()
            val scopeId = if (assistant.useGlobalMemory) {
                MemoryRepository.GLOBAL_MEMORY_ID
            } else {
                currentConversation.assistantId.toString()
            }
            runCatching {
                memoryRepository.addMemory(
                    assistantId = scopeId,
                    content = text,
                    sourceConversationId = currentConversation.id.toString(),
                )
            }.onSuccess {
                // L7-F6 - the action used to be silent; the sheet closes and the user
                // cannot tell a save from a no-op.
                onDone(true)
            }.onFailure {
                Log.w(TAG, "rememberMessage failed: ${it.message}", it)
                onDone(false)
            }
        }
    }

    /**
     * SOTA round - per-conversation memory switch. null restores the default (inherit the
     * assistant's enableMemory); true/false pins recall for this conversation only.
     */
    fun setConversationMemoryEnabled(enabled: Boolean?) {
        viewModelScope.launch {
            // Phase A full-protocol round - sync + persist through ChatService so the toggle
            // survives session eviction; the state-only update used to silently revert.
            chatService.setConversationMemoryEnabled(_conversationId, enabled)
        }
    }

    // ---- audit/rooms P4 - room membership and routing ----

    /**
     * Whether the room sheet is open. Lives here rather than in the page because two surfaces
     * open it (the room strip above the transcript and the drawer's room row), and two copies of
     * "is it open" is how the sheet ends up rendered twice.
     */
    val roomSheetVisible = MutableStateFlow(false)

    fun openRoomSheet() {
        roomSheetVisible.value = true
    }

    fun dismissRoomSheet() {
        roomSheetVisible.value = false
    }

    /**
     * The room's routing mode. [RoomMode.NONE] ends the room: the messages, the speaker tags and
     * the pass markers all stay - ending a room must not delete what its rounds produced.
     */
    fun setRoomMode(mode: RoomMode) {
        updateRoom { it.copy(roomMode = mode) }
    }

    /**
     * Adds a member, promoting a 1:1 chat into a room: the conversation's own assistant becomes
     * the host, and the mode defaults to [RoomMode.MENTION] (one reply) rather than the expensive
     * open floor. Refused at [RoomScheduler.MAX_MEMBERS]. The new member (and, when this makes the
     * room, the host) gets any missing voice card and role drafted in the background.
     */
    fun addRoomMember(memberId: Uuid) {
        var drafts = emptyList<Uuid>()
        updateRoom { conversation ->
            val host = conversation.roomHostId ?: conversation.assistantId
            val members = RoomScheduler.members(host, conversation.participants)
            when {
                members.contains(memberId) -> conversation
                members.size >= RoomScheduler.MAX_MEMBERS -> conversation
                else -> {
                    drafts = if (conversation.roomMode.isRoom) listOf(memberId) else members + memberId
                    conversation.copy(
                        participants = members + memberId,
                        roomHostId = host,
                        roomMode = conversation.roomMode.takeIf { it.isRoom } ?: RoomMode.MENTION,
                        // A room whose members all share one model: the newcomer gets it too.
                        roomConfig = if (conversation.roomMode.isRoom) {
                            me.rerere.rikkahub.room.RoomModels.joining(conversation.roomConfig, members, memberId)
                        } else {
                            conversation.roomConfig
                        },
                    )
                }
            }
        }
        if (drafts.isNotEmpty()) me.rerere.rikkahub.room.draftMissingRoomPersonas(chatService.appScope, drafts)
    }

    /**
     * Removes a member. Refused at [RoomScheduler.MIN_MEMBERS]: one member is a 1:1 chat, and a
     * room whose roster is one assistant would keep paying the group preamble for nothing.
     * Removing the host hands the host badge to the first remaining member.
     */
    fun removeRoomMember(memberId: Uuid) {
        updateRoom { conversation ->
            val host = conversation.roomHostId ?: conversation.assistantId
            val members = RoomScheduler.members(host, conversation.participants)
            if (members.size <= RoomScheduler.MIN_MEMBERS) return@updateRoom conversation
            val remaining = members - memberId
            if (remaining.size < RoomScheduler.MIN_MEMBERS) return@updateRoom conversation
            conversation.copy(
                participants = remaining,
                roomHostId = if (memberId == host) remaining.first() else host,
            )
        }
    }

    /** Rooms: what each member is doing right now. */
    val roomPresence: kotlinx.coroutines.flow.StateFlow<me.rerere.rikkahub.room.RoomPresence> =
        chatService.roomPresenceFlow(_conversationId)

    fun continueRoomHops(): Boolean = chatService.continueRoomHops(_conversationId)

    /** Rooms: re-ask what [message] answered, as [member] instead. */
    fun askRoomMemberInstead(message: UIMessage, member: Uuid) {
        WebCompanionTurns.clear(_conversationId)
        chatService.regenerateAtMessage(_conversationId, message, requestedSpeaker = member)
    }

    /**
     * Rooms (C3): takes [message] aside with [members] (one or two, the first hosts) in a new room
     * of their own titled [title]; returns its id, or null when it could not be saved.
     */
    suspend fun takeRoomAside(message: UIMessage, members: List<Uuid>, title: String): Uuid? = try {
        val names = settingsStore.settingsFlow.value.assistants.associate { it.id to it.name }
        val aside = me.rerere.rikkahub.room.RoomAside.child(conversation.value, message, members, names, title)
        conversationRepo.insertConversation(aside)
        aside.id
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (failed: Exception) {
        Log.w(TAG, "aside not saved", failed)
        null
    }

    /** Rooms (C3): this aside is closed; its line goes to the room (on the service's scope). */
    fun closeRoomAside() = chatService.closeRoomAside(_conversationId)

    /** Rooms: a note for a working member, read at its next step. */
    fun nudgeRoomMember(member: Uuid, text: String) = chatService.nudgeRoomMember(_conversationId, member, text)

    /** Rooms: record the owner's pick on a split decision (a member id, or "settle"). */
    fun markRoomSplit(messageId: Uuid, decided: String) {
        chatService.updateConversationState(_conversationId) { conversation ->
            conversation.updateRoomMessage(messageId) { message ->
                message.copy(
                    annotations = message.annotations.map { annotation ->
                        if (annotation is me.rerere.ai.ui.UIMessageAnnotation.RoomSplit) annotation.copy(decided = decided) else annotation
                    },
                )
            }
        }
        viewModelScope.launch { chatService.saveLiveState(_conversationId) }
    }

    /**
     * Rooms: "Sum up" on the standing line; the host writes a short synthesis of where the room
     * stands (on the service's scope, so leaving the chat does not cut it).
     */
    fun sumUpRoom() = chatService.sumUpRoom(_conversationId)
    fun answerRoomChatOrTask(partOfTask: Boolean) = chatService.answerRoomChatOrTask(_conversationId, partOfTask)

    /**
     * Crew (B7) - "Bring the crew in": this 1:1 chat becomes a crew chat with its lead's crew
     * ([me.rerere.rikkahub.ui.pages.chat.room.CrewChat.bringIn]). Whoever joins without a voice
     * card or a role gets them drafted in the background, as adding a member does.
     */
    fun bringCrewIn() {
        val stored = settings.value
        val lead = stored.getAssistantById(conversation.value.assistantId) ?: return
        var joined = emptyList<Uuid>()
        updateRoom { conversation ->
            me.rerere.rikkahub.ui.pages.chat.room.CrewChat.bringIn(conversation, lead, stored.assistants).also { next ->
                joined = if (next.roomMode.isRoom && !conversation.roomMode.isRoom) next.participants else emptyList()
            }
        }
        if (joined.isNotEmpty()) me.rerere.rikkahub.room.draftMissingRoomPersonas(chatService.appScope, joined)
    }

    /** Rooms: what changed the mind marked on [messageId] (asked once, then kept on the reply). */
    suspend fun explainRoomMindChange(messageId: Uuid) = chatService.explainRoomMindChange(_conversationId, messageId)

    /** Ends the room's team task. */
    fun endTeamTask() {
        viewModelScope.launch { chatService.endTeamTask(_conversationId) }
    }

    fun dismissRoomHops() = chatService.dismissRoomHops(_conversationId)

    fun allowRoomOnce() = chatService.allowRoomOnce(_conversationId)

    /** Any room setting (voices, per-room models, budget, agent talk, purpose). */
    fun updateRoomConfig(transform: (me.rerere.rikkahub.room.RoomConfig) -> me.rerere.rikkahub.room.RoomConfig) {
        // The last pass of the state update is the one kept, so its before and after are what changed.
        var change: Pair<me.rerere.rikkahub.room.RoomConfig, me.rerere.rikkahub.room.RoomConfig>? = null
        updateRoom { conversation ->
            val next = transform(conversation.roomConfig)
            change = conversation.roomConfig to next
            conversation.copy(roomConfig = next)
        }
        // A standup just switched on: the hourly check is armed now (with none set it is not armed).
        change?.let { (before, after) ->
            try {
                me.rerere.rikkahub.service.RoomStandupWorker.armIfTurnedOn(context, before, after)
            } catch (e: Exception) {
                Log.w("ChatVM", "standup check not armed; the next app start arms it", e)
            }
        }
    }

    /** The "+" sheet's Model in a room: [modelId] for every member, in this room only. */
    fun setRoomModelForEveryone(modelId: Uuid) {
        updateRoom { conversation ->
            val members = RoomScheduler.members(conversation.roomHostId ?: conversation.assistantId, conversation.participants)
            conversation.copy(roomConfig = me.rerere.rikkahub.room.RoomModels.forEveryone(conversation.roomConfig, members, modelId))
        }
    }

    /** The "+" sheet's Thinking in a room: [level] for every member; null = each agent's own. */
    fun setRoomReasoning(level: me.rerere.ai.core.ReasoningLevel?) {
        updateRoomConfig { it.copy(reasoning = level?.name) }
    }

    /** The room's send gate, read at the tap: null outside a room (see RoomModels.sendGate). */
    fun roomSendGate(): Boolean? = me.rerere.rikkahub.room.RoomModels.sendGate(conversation.value, settings.value)

    /** An agent's colour everywhere (null = automatic). */
    fun setAgentAccent(member: Uuid, kiln: me.rerere.rikkahub.ui.theme.Kiln?) {
        viewModelScope.launch {
            settingsStore.update { settings ->
                settings.copy(
                    assistants = settings.assistants.map { if (it.id == member) it.copy(accent = kiln?.wire) else it }
                )
            }
        }
    }

    /** "Raise limit": doubles today's room budget. */
    fun raiseRoomBudget() {
        updateRoom { conversation ->
            val cap = conversation.roomConfig.capUsd ?: return@updateRoom conversation
            conversation.copy(roomConfig = conversation.roomConfig.withCap(cap * 2))
        }
        chatService.updateRoomPresence(_conversationId) { it.copy(budgetStop = false) }
    }

    /** Only a member can host; an id outside the roster is ignored. */
    fun setRoomHost(memberId: Uuid) {
        updateRoom { conversation ->
            val host = conversation.roomHostId ?: conversation.assistantId
            val members = RoomScheduler.members(host, conversation.participants)
            // The whole roster goes into participants: the round start strips the host from
            // that list, so changing only the host id used to drop the previous host entirely.
            if (memberId !in members) conversation
            else conversation.copy(roomHostId = memberId, participants = members)
        }
    }

    /**
     * Persist a room edit through ChatService, which writes the row AND the live session: a
     * DB-only write is reverted by the next post-turn snapshot (the same class of bug the
     * memory toggle had before it went through the service).
     */
    private fun updateRoom(mutate: (Conversation) -> Conversation) {
        // The live session is the source of truth the transcript renders from, and it is the
        // only writer that works for a chat that has not been persisted yet: persistConversation-
        // Snapshot() deliberately refuses rows it does not own (a DB-only write there is a silent
        // no-op, which is how adding the second assistant appeared to do nothing on device).
        var changed = false
        chatService.updateConversationState(_conversationId) { current ->
            val next = mutate(current)
            if (next != current) changed = true
            next
        }
        if (!changed) return
        // Write-through is best-effort: an existing row persists immediately, a new chat picks
        // the roster up with its first turn.
        viewModelScope.launch {
            runCatching { chatService.saveLiveState(_conversationId) }
                .onFailure { Log.w("ChatVM", "room edit did not persist yet", it) }
        }
    }

    /**
     * SOTA round - send an image-edit instruction for an existing image: the image rides the
     * message as an attachment and the text asks the model to run edit_image on it, so the
     * whole pipeline (provider call, inline variants, history, cost tracking) stays the
     * normal chat one.
     */
    fun editImageMessage(imageUrl: String, prompt: String) {
        val instruction = prompt.trim()
        if (instruction.isBlank()) return
        chatService.sendMessage(
            conversationId = _conversationId,
            content = buildImageEditParts(imageUrl, instruction),
            ticket = typedHereTicket(),
            ownerTyped = true,
        )
    }

    fun toggleMessageFavorite(node: MessageNode) {
        viewModelScope.launch {
            val currentlyFavorited = favoriteRepository.isNodeFavorited(_conversationId, node.id)
            if (currentlyFavorited) {
                favoriteRepository.removeNodeFavorite(_conversationId, node.id)
            } else {
                favoriteRepository.addNodeFavorite(
                    NodeFavoriteTarget(
                        conversationId = _conversationId,
                        conversationTitle = conversation.value.title,
                        nodeId = node.id,
                        node = node
                    )
                )
            }

            chatService.updateConversationState(_conversationId) { currentConversation ->
                currentConversation.copy(
                    messageNodes = currentConversation.messageNodes.map { existingNode ->
                        if (existingNode.id == node.id) {
                            existingNode.copy(isFavorite = !currentlyFavorited)
                        } else {
                            existingNode
                        }
                    }
                )
            }
        }
    }

}

/** C4 - a room keeps a seen mark for its "Since you left" card; plain chats and asides do not. */
private fun Conversation.keepsSeenMark(): Boolean = roomMode.isRoom && roomConfig.asideOf == null

/** The newest message the chat shows in any form (a folded near-copy too), as the seen mark reads it. */
private fun Conversation.newestShownMs(): Long? = me.rerere.rikkahub.room.RoomSeen.newestShownMs(currentMessages)
