package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.usage.generateBackgroundText
import android.app.Application
import android.content.Context
import android.util.Log
import androidx.core.net.toUri
import kotlinx.coroutines.CancellationException
import kotlinx.datetime.toLocalDateTime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.completeWith
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.FlowPreview
import me.rerere.rikkahub.service.chat.WaitingOnOwner
import me.rerere.rikkahub.service.chat.pendingCallIds
import me.rerere.rikkahub.service.chat.waitingIn
import me.rerere.rikkahub.service.chat.WebCompanionTurns
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.finishPendingTools
import me.rerere.rikkahub.data.model.updateRoomMessage
import me.rerere.ai.ui.canResumeToolExecution
import me.rerere.ai.ui.finishToolsWhere
import me.rerere.ai.ui.isEmptyInputMessage
import me.rerere.common.android.Logging
import me.rerere.rikkahub.AppScope
import android.app.PendingIntent
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import me.rerere.rikkahub.CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID
import me.rerere.rikkahub.costguards.BudgetAlertEvaluator
import me.rerere.rikkahub.costguards.BudgetAlertStateStore
import me.rerere.rikkahub.costguards.TokenBudgetTracker
import me.rerere.rikkahub.service.chat.ChatCompactionController
import me.rerere.rikkahub.service.chat.ChatApprovalController
import me.rerere.rikkahub.service.chat.ChatConversationMutationController
import me.rerere.rikkahub.service.chat.ChatAuxJobController
import me.rerere.rikkahub.service.chat.ChatNotificationController
import me.rerere.rikkahub.service.chat.ChatRoomRoundController
import me.rerere.rikkahub.utils.sendNotification
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.GenerationLoop
import me.rerere.rikkahub.data.ai.CompactedMessageView
import me.rerere.rikkahub.data.ai.ReflectionPolicy
import me.rerere.rikkahub.data.ai.TranslationHandler
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.ai.tools.ChatToolFactory
import me.rerere.rikkahub.data.ai.tools.LocalTools
import me.rerere.rikkahub.data.preferences.isWorkspaceToolName
import me.rerere.rikkahub.data.files.SkillManager
import me.rerere.rikkahub.data.ai.transformers.DocumentAsPromptTransformer
import me.rerere.rikkahub.data.ai.transformers.OcrTransformer
import me.rerere.rikkahub.data.ai.transformers.PlaceholderTransformer
import me.rerere.rikkahub.data.ai.transformers.PromptInjectionTransformer
import me.rerere.rikkahub.data.ai.transformers.TemplateTransformer
import me.rerere.rikkahub.data.ai.transformers.TimeReminderTransformer
import me.rerere.rikkahub.data.ai.transformers.WorkspaceReminderTransformer
import me.rerere.rikkahub.data.event.AppEventBus
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.DEFAULT_AUTO_MODEL_ID
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.datastore.getCompactionContextLength
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.datastore.getCurrentChatModel
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.addVariant
import me.rerere.rikkahub.service.chat.turn.TurnRunner
import me.rerere.rikkahub.data.model.markBranched
import me.rerere.rikkahub.data.model.mergeRestoredSnapshot
import me.rerere.rikkahub.room.RoomTaskStore
import me.rerere.rikkahub.room.RoomWake
import me.rerere.rikkahub.data.model.ConversationCompaction
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.AssistantAffectScope
import me.rerere.rikkahub.subagent.SubAgentRegistry
import me.rerere.rikkahub.data.model.localFileUrls
import me.rerere.rikkahub.data.model.replaceRegexes
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.data.repository.ChatBinNote
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.rehomeRestoredChat
import me.rerere.rikkahub.data.repository.FolderRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

private const val TAG = "ChatService"
private const val WAITING_RECHECK_MS = 300L

// Weekly memory-health digest notification.
private const val MEMORY_DIGEST_CHANNEL = "memory_digest"
private const val MEMORY_DIGEST_NOTIFICATION_ID = 7611

/** An MCP server name usable in the `mcp__<name>__tool`
 *  surface: non-empty, English letters + digits only (shared by the error surface and the
 *  drop-invalid-server filter). */

/** SOTA plan 6.1 - panel bounds: models asked, prompt/answer caps, per-model timeout. */
internal const val PANEL_MAX_MODELS = 3
internal const val PANEL_PROMPT_MAX_CHARS = 8_000
internal const val PANEL_ANSWER_MAX_CHARS = 12_000
internal const val PANEL_TIMEOUT_MS = 60_000L

/** SOTA plan 11 - panel thread caps: at most 6 prior turns / 12k chars per model. */
internal const val PANEL_THREAD_MAX_TURNS = 6
internal const val PANEL_THREAD_MAX_CHARS = 12_000

/** Aux-generation kind tracked by [AuxJobRegistry]. */
internal enum class AuxJobKind { TITLE, EXTRACTION, COMPACTION_DISTILL, COMPANION, COMMITMENTS, ROOM_SPLIT, ROOM_MINUTES, ROOM_STANDING, TASK_CHECK }

/**
 * Tracks the in-flight aux job (title, extraction...) per (conversation, kind) so a burst of aux
 * generations can't pile up against the same llama.cpp server slot and evict the main
 * conversation's cached prompt prefix. [launch] cancels-and-replaces any previous job
 * registered for the same key, except memory work (extraction, distillation), which every turn
 * keeps; [cancelForNewTurn] stops one conversation's other jobs and [cancelAll] stops all of them,
 * without touching another conversation's. Jobs deregister themselves on completion (success,
 * failure, or cancellation) so the map never accumulates entries for finished work.
 * Extracted as a small dependency-free class so this is unit-testable without an Android
 * runtime or a constructed [ChatService].
 */
/**
 * Decision helper for coalescing the per-chunk streaming state apply.
 * Chunks arrive at 20-100/s; merging each into the conversation state (and the UI
 * recomposition that follows) was the dominant main-thread cost of streaming. Apply at
 * most once per [minIntervalMs]; callers pass force=true for events that must not wait
 * (tool-breadcrumb persistence) and flush the trailer at stream completion. Extracted as
 * a small dependency-free class so this is unit-testable without a constructed ChatService.
 *
 * One monotonic [clock] for both the apply decision and the trailing flush: the flush used to
 * wait a fixed interval on its own and never count as an apply, so the next chunk applied again
 * about 1 ms later, then nothing for about 60 ms (a visible stutter).
 */
internal class StreamStateCoalescer(
    private val minIntervalMs: Long = STREAM_STATE_MIN_INTERVAL_MS,
    private val clock: () -> Long = { android.os.SystemClock.uptimeMillis() },
) {
    // Room members may collect off Main while the trailing flush runs on Main.
    @Volatile
    private var lastAppliedAtMs = Long.MIN_VALUE / 2

    fun shouldApply(nowMs: Long = clock(), force: Boolean = false): Boolean {
        if (force || nowMs - lastAppliedAtMs >= minIntervalMs) {
            lastAppliedAtMs = nowMs
            return true
        }
        return false
    }

    /** How long a held chunk waits for its trailing flush: until the interval since the last apply passed. */
    fun trailingDelayMs(nowMs: Long = clock()): Long = (lastAppliedAtMs + minIntervalMs - nowMs).coerceAtLeast(0L)

    /** The trailing flush applied the held chunk: it counts as an apply. */
    fun markApplied(nowMs: Long = clock()) {
        lastAppliedAtMs = nowMs
    }
}

internal const val STREAM_STATE_MIN_INTERVAL_MS = 50L

internal class AuxJobRegistry {
    private val jobs = ConcurrentHashMap<Pair<Uuid, AuxJobKind>, Job>()

    // Memory work is kept per turn, not per key: replacing by key would also kill turn N's
    // extraction once turn N+1 finished, and its guard has already recorded that turn as done.
    private val kept = ConcurrentHashMap<Uuid, MutableSet<Job>>()

    fun launch(
        scope: CoroutineScope,
        conversationId: Uuid,
        kind: AuxJobKind,
        block: suspend () -> Unit,
    ): Job {
        if (kind in KEPT) {
            val job = scope.launch(start = CoroutineStart.LAZY) { block() }
            // Adding and the last job's removal go through compute, so a chat's entry leaves with
            // its last memory job and a job launched meanwhile never lands in a dropped set.
            kept.compute(conversationId) { _, set -> (set ?: ConcurrentHashMap.newKeySet()).also { it += job } }
            job.invokeOnCompletion {
                kept.computeIfPresent(conversationId) { _, set -> set.also { it.remove(job) }.takeIf { it.isNotEmpty() } }
            }
            job.start()
            return job
        }
        val key = conversationId to kind
        jobs[key]?.cancel()
        // LAZY-start + register-before-start (mirrors ConversationSession.setJob) so the
        // completion handler below can never fire before the job is in the map.
        val job = scope.launch(start = CoroutineStart.LAZY) { block() }
        job.invokeOnCompletion { jobs.remove(key, job) }
        jobs[key] = job
        job.start()
        return job
    }

    /** A new turn: the old turn's helpers stop (they would save over it); its memory work goes on. */
    fun cancelForNewTurn(conversationId: Uuid) {
        jobs.keys
            .filter { it.first == conversationId }
            .forEach { key -> jobs[key]?.cancel() }
    }

    /** The chat is gone: everything stops. */
    fun cancelAll(conversationId: Uuid) {
        cancelForNewTurn(conversationId)
        kept.remove(conversationId)?.forEach { it.cancel() }
    }

    /** True while a job is registered for this key. Test-observability hook for the
     *  deregister-on-completion guarantee [launch] documents. */
    internal fun isTracked(conversationId: Uuid, kind: AuxJobKind): Boolean =
        jobs.containsKey(conversationId to kind)

    /** True while the chat has memory work (extraction, distillation) registered. Test-observability hook. */
    internal fun hasMemoryWork(conversationId: Uuid): Boolean = kept.containsKey(conversationId)

    private companion object {
        val KEPT = setOf(AuxJobKind.EXTRACTION, AuxJobKind.COMPACTION_DISTILL)
    }
}

/**
 * Opening a chat makes its assistant the app's current one only when the owner opened it on the
 * chat screen. Every scheduled-job run, Telegram message, sub-agent, skill test and web request
 * opened its chat the same way, so the assistant the owner had picked kept switching behind
 * their back.
 */
internal suspend fun selectAssistantOnOpen(selectAssistant: Boolean, assistantId: Uuid, settingsStore: SettingsStore) {
    if (selectAssistant) settingsStore.updateAssistant(assistantId)
}

/** Rooms: how long a room is quiet before today's minutes are written. */
internal const val ROOM_MINUTES_QUIET_MS = 90_000L

/** D5: the relevance check may hold a turn back this long at most. */
// E4 - it runs before the first word of every recalled turn: 3 s was a long wait for a
// 200-token answer, and a check that has not answered by now keeps everything anyway.
private const val MEMORY_RELEVANCE_TIMEOUT_MS = 1_500L

/** E1 - a mid-task note is a redirect, not a document. */
private const val MAX_STEER_CHARS = 2_000

class ChatService(
    internal val context: Application,
    internal val appScope: AppScope,
    private val appEventBus: AppEventBus,
    internal val settingsStore: SettingsStore,
    internal val conversationRepo: ConversationRepository,
    internal val memoryRepository: MemoryRepository,
    internal val generationLoop: GenerationLoop,
    internal val translationHandler: TranslationHandler,
    internal val templateTransformer: TemplateTransformer,
    internal val providerManager: ProviderManager,
    internal val localTools: me.rerere.rikkahub.data.ai.tools.LocalToolSource,
    internal val chatToolFactory: ChatToolFactory,
    val mcpManager: McpManager,
    internal val filesManager: FilesManager,
    internal val skillManager: SkillManager,
    internal val toolApprovalPreferences: me.rerere.rikkahub.data.preferences.ToolApprovalPreferences,
    internal val toolApprovalStats: me.rerere.rikkahub.data.preferences.ToolApprovalStatsStore,
    internal val workspaceRepository: WorkspaceRepository,
    internal val folderRepository: FolderRepository,
    private val subAgentRegistry: SubAgentRegistry,
    internal val okHttpClient: okhttp3.OkHttpClient,
    internal val researchRunDao: me.rerere.rikkahub.data.db.dao.ResearchRunDao,
    internal val agentRunRepository: me.rerere.rikkahub.data.agentrun.AgentRunRepository,
    internal val companionPreferences: me.rerere.rikkahub.data.companion.CompanionPreferences,
    internal val commitmentStore: me.rerere.rikkahub.data.commitments.CommitmentStore,
    internal val journalStore: me.rerere.rikkahub.data.ai.memory.JournalStore,
    /** The background-generation foreground service; the test rig passes a no-op. */
    private val foregroundGate: ChatForegroundGate = ChatGenerationForegroundService,
    /** Queued messages and steer notes kept across process death. */
    internal val queuedInputStore: QueuedInputStore = QueuedInputStore(context),
    /** Where background research keeps its checkpoints; a deleted chat's runs drop theirs (null: none to drop). */
    private val researchCheckpoints: me.rerere.rikkahub.data.ai.research.ResearchCheckpointStore? = null,
) {
    // workspace 系统提示注入 (依赖 workspaceRepository, 故在类内构造)
    internal val workspaceReminderTransformer = WorkspaceReminderTransformer(workspaceRepository)

    // 统一会话管理
    internal val sessions = ConcurrentHashMap<Uuid, ConversationSession>()
    private val _sessionsVersion = MutableStateFlow(0L)

    // Aux-generation jobs (title, extraction...), keyed per conversation - see AuxJobRegistry.
    private val auxJobs = AuxJobRegistry()

    /**
     * Per-conversation mutex serialising state-mutating operations: handleToolApproval,
     * stopGeneration, the chunk-handling save path, and explicit DB writes. Without this
     * the audit reports identified multiple write races where a fresh approval mutation
     * gets clobbered by a concurrent write from a stale snapshot. Generation chunks
     * themselves are NOT held under this mutex — only the persist boundaries.
     */
    private val sessionMutexes = ConcurrentHashMap<Uuid, Mutex>()
    internal fun mutexFor(conversationId: Uuid): Mutex =
        sessionMutexes.getOrPut(conversationId) { Mutex() }

    private val compactionMutexes = ConcurrentHashMap<Uuid, Mutex>()
    internal fun compactionMutexFor(conversationId: Uuid): Mutex =
        compactionMutexes.getOrPut(conversationId) { Mutex() }

    /** Serialises full conversation rewrites, including periodic streaming snapshots. */
    private val persistenceMutexes = ConcurrentHashMap<Uuid, Mutex>()

    internal fun persistenceMutexFor(conversationId: Uuid): Mutex =
        persistenceMutexes.getOrPut(conversationId) { Mutex() }

    /**
     * 2026-10-03 perf round - streaming persistence (slice 1) extracted into its own class;
     * the shared [persistenceMutexFor] and the Room write stay here because the same mutex
     * serializes explicit saves against stream flushes (see ChatStreamingPersistence).
     */
    internal val streamingPersistence = ChatStreamingPersistence(
        mutexFor = ::persistenceMutexFor,
        conversationValue = { id -> getConversationFlow(id).value },
        generatingSessionIds = { generatingConversationIds() },
        persistSnapshot = { conversationId, conversation, updateSearchIndex ->
            persistConversationSnapshot(conversationId, conversation, updateSearchIndex)
        },
        clock = { android.os.SystemClock.uptimeMillis() },
        // A streamed chunk only marks the chat; the save runs here, never on the collector.
        writerScope = appScope,
        writerContext = Dispatchers.IO,
    )

    // This starts before the chat coroutine is dispatched, so a user can background the app
    // immediately after pressing Send without racing the foreground-service promotion.
    internal val foregroundWorkTracker = ForegroundWorkTracker(
        onFirstAcquire = { foregroundGate.start(context) },
        onLastRelease = { foregroundGate.stop(context) },
    )


    /**
     * Hydrate the in-memory session for [conversationId] from disk if it's currently
     * blank. Used by entry points (callback handlers, approval handlers) that may be hit
     * after a process restart with an empty session map — without this they read an
     * empty Conversation, mutate it, and `saveConversation` then OVERWRITES the persisted
     * state with empty content (silent data loss). Idempotent and cheap when the session
     * is already populated.
     */
    suspend fun ensureHydrated(conversationId: Uuid) {
        val session = getOrCreateSession(conversationId)
        if (session.state.value.messageNodes.isEmpty()) {
            val fromDb = conversationRepo.getConversationById(conversationId) ?: return
            if (fromDb.messageNodes.isNotEmpty()) {
                session.state.value = fromDb
            }
        }
        repairDanglingGenerationArtifacts(conversationId)
    }

    /**
     * Repairs a conversation before a send: hydrate, then close the tool states that would
     * otherwise block dispatch or become invisible ghosts (a stale user-approved tool, an
     * interrupted Pending/Auto tool). Shared by the queued-send path and headless senders so
     * both get the same guarantee in the same order.
     */
    suspend fun prepareHeadlessConversation(conversationId: Uuid) {
        ensureHydrated(conversationId)
        approval.finishInterruptedPendingTools(conversationId)
        approval.closeStaleApprovedToolsBeforeSend(conversationId)
    }

    /**
     * Full-protocol round - a process kill mid-generation leaves two stale artifacts that
     * nothing repairs: (a) the ongoing live-update notification is only cancelled from
     * onCompletion paths, so it can sit in the shade forever; (b) persisted Reasoning
     * parts keep finishedAt == null, so the reopened conversation shows a forever-
     * "thinking" card running a 50 ms ticker. Both are safe to repair whenever the
     * conversation is hydrated and no generation job is running in this process.
     */
    private fun repairDanglingGenerationArtifacts(conversationId: Uuid) {
        val session = sessions[conversationId] ?: return
        if (session.getJob() != null) return
        // (a) stale live-update notification: it posts under a stable (tag, fixed id) pair
        // , so this also cancels leftovers from a previous process now.
        runCatching { notifications.cancelLiveUpdateNotification(conversationId) }
            .onFailure { Log.w(TAG, "stale live-update cancel failed", it) }
        // (b) close dangling reasoning blocks.
        val current = session.state.value
        var changed = false
        val repairedNodes = current.messageNodes.map { node ->
            val hasDangling = node.messages.any { message ->
                message.parts.any { it is UIMessagePart.Reasoning && it.finishedAt == null }
            }
            if (!hasDangling) {
                node
            } else {
                changed = true
                node.copy(messages = node.messages.map { message ->
                    message.copy(parts = message.parts.map { part ->
                        if (part is UIMessagePart.Reasoning && part.finishedAt == null) {
                            part.copy(finishedAt = kotlin.time.Clock.System.now())
                        } else {
                            part
                        }
                    })
                })
            }
        }
        if (changed) {
            session.state.value = current.copy(messageNodes = repairedNodes)
            val repaired = session.state.value
            appScope.launch {
                runCatching { saveConversation(conversationId, repaired) }
                    .onFailure { Log.w(TAG, "dangling-reasoning repair save failed", it) }
            }
        }
    }

    // 错误状态
    private val _errors = MutableStateFlow<List<ChatError>>(emptyList())
    val errors: StateFlow<List<ChatError>> = _errors.asStateFlow()

    /**
     * Count of recorded errors; headless supervisors snapshot this before
     * their run so only errors from THEIR run count as failure evidence.
     */
    fun errorCount(): Int = _errors.value.size

    /**
     * The most recent error recorded at/after [sinceIndex] for
     * [conversationId] (or an app-level one). A failed generation completes normally from
     * the session's perspective; without this check headless supervisors (sub-agent, cron)
     * recorded failed runs as successful.
     */
    fun terminalFailureFor(conversationId: Uuid, sinceIndex: Int): String? =
        _errors.value.drop(sinceIndex)
            .lastOrNull {
                (it.conversationId == conversationId || it.conversationId == null) &&
                    it.origin != ChatErrorOrigin.WARNING
            }
            ?.let { e -> e.title?.takeIf { it.isNotBlank() } ?: e.error.message ?: "generation failed" }

    fun addError(
        error: Throwable,
        conversationId: Uuid? = null,
        title: String? = null,
        solution: ChatErrorSolution? = null,
        origin: ChatErrorOrigin = ChatErrorOrigin.ACTION,
    ) {
        if (error is CancellationException) return
        _errors.update {
            it + ChatError(
                title = title,
                error = error,
                conversationId = conversationId,
                solution = solution,
                kind = classifyChatError(error),
                origin = origin,
            )
        }
    }

    fun dismissError(id: Uuid) {
        _errors.update { list -> list.filter { it.id != id } }
    }

    fun clearAllErrors() {
        _errors.value = emptyList()
    }

    /** "Clear all" on a chat clears that chat's errors (and app-level ones), not other chats'. */
    fun clearErrors(conversationId: Uuid) {
        _errors.update { list -> list.filterNot { it.conversationId == conversationId || it.conversationId == null } }
    }

    /** Approval handled: drop the shade prompt that asked for it. */
    internal fun cancelToolApprovalNotification(conversationId: Uuid) {
        runCatching { notifications.cancelToolApprovalNotification(conversationId) }
    }

    // 生成完成流
    // Buffered: emit() is the generation job's LAST statement, so an
    // unbuffered flow made a slow subscriber part of the turn's critical path (a hung
    // Telegram send kept the turn "running" and the queue blocked).
    internal val _generationDoneFlow = MutableSharedFlow<TurnDone>(extraBufferCapacity = 64)
    val generationDoneFlow: Flow<Uuid> = _generationDoneFlow.map { it.conversationId }

    /** The same events with what the turn started from: the Telegram relay reads these. */
    val turnDoneFlow: SharedFlow<TurnDone> = _generationDoneFlow.asSharedFlow()

    /** The chat's last reply right now, taken when a turn starts (see [TurnDone]). */
    internal fun replyMark(conversationId: Uuid): ReplyMark? = getConversationFlow(conversationId).value.lastReplyMark()

    // 前台状态管理
    private val _isForeground = MutableStateFlow(false)
    val isForeground: StateFlow<Boolean> = _isForeground.asStateFlow()

    // Chats on screen now (a chat page between resume and pause): a reply finishing there is read.
    internal val conversationsOnScreen: MutableSet<Uuid> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    fun setConversationOnScreen(conversationId: Uuid, onScreen: Boolean) {
        if (onScreen) conversationsOnScreen += conversationId else conversationsOnScreen -= conversationId
    }

    private val lifecycleObserver = LifecycleEventObserver { _, event ->
        when (event) {
            Lifecycle.Event.ON_START -> _isForeground.value = true
            Lifecycle.Event.ON_STOP -> {
                _isForeground.value = false
                // A user leaving the app does not cancel AppScope generation. Flush the latest
                // in-memory stream state while the process is still alive so returning to the
                // conversation (or an imminent process kill) never falls behind the UI.
                appScope.launch(Dispatchers.IO) {
                    runCatching { streamingPersistence.flush() }
                        .onFailure { Log.w(TAG, "flushStreamingPersistence on stop failed", it) }
                }
            }
            else -> {}
        }
    }

    init {
        registerOnMain(
            isMain = android.os.Looper.myLooper() == android.os.Looper.getMainLooper(),
            register = { ProcessLifecycleOwner.get().lifecycle.addObserver(lifecycleObserver) },
            post = { block -> appScope.launch(Dispatchers.Main.immediate) { block() } },
        )
    }

    /**
     * This is a PROCESS-LIFETIME singleton: the lifecycle observer
     * must stay registered for as long as the process lives (its ON_STOP arm is the
     * post-background streaming-flush guarantee), so production deliberately never calls
     * this. It exists for TESTS that construct ChatService repeatedly in one JVM — without
     * it, each instance would leave an observer behind. The "unremoved observer" the audit
     * flagged is one bounded, intended registration per process.
     */
    fun cleanup() = runCatching {
        ProcessLifecycleOwner.get().lifecycle.removeObserver(lifecycleObserver)
        sessions.values.forEach { it.cleanup() }
        sessions.clear()
        sessionMutexes.clear()
        compactionMutexes.clear()
        persistenceMutexes.clear()
        streamingPersistence.clearAll()
    }.onFailure {
        // Don't let a teardown hiccup escape, but don't swallow it silently either —
        // a failure here can leave the lifecycle observer registered (slow leak).
        Log.w(TAG, "cleanup failed", it)
    }

    // ---- Session 管理 ----

    internal fun getOrCreateSession(conversationId: Uuid): ConversationSession {
        return sessions.computeIfAbsent(conversationId) { id ->
            val settings = settingsStore.settingsFlow.value
            ConversationSession(
                id = id,
                initial = Conversation.ofId(
                    id = id,
                    assistantId = settings.getCurrentAssistant().id
                ),
                // Sessions no longer inherit Dispatchers.Main: the idle-check
                // and queue-dispatch launches are CPU/IO work (all state writes are
                // StateFlows, safe off-main). Work that needs Main hops explicitly.
                scope = CoroutineScope(appScope.coroutineContext + Dispatchers.Default),
                onIdle = { removeSession(it) },
                onGenerationFinished = { id, cause ->
                    val session = sessions[id]
                    // A room's cut-in kept for this job never carries over to the next one.
                    roomParallel.jobEnded(id)
                    if (cause != null) session?.messageQueue?.pause()
                    // Stopped: his chat-room follow-up stays in the chat, unanswered, like any stopped round.
                    if (cause != null) session?.roomFollowUp = false
                    // W0.4 - the reply's numbers for the phone course (warn level: release keeps it).
                    session?.state?.value?.messageNodes?.lastOrNull()?.currentMessage
                        ?.takeIf { it.role == me.rerere.ai.core.MessageRole.ASSISTANT }
                        ?.let { Log.w(me.rerere.rikkahub.service.chat.TURN_STATS_TAG, me.rerere.rikkahub.service.chat.turnStatsLine(id, it)) }
                    if (session?.state?.value?.currentMessages?.any { message ->
                            message.parts.any { it is UIMessagePart.Tool && it.isPending }
                        } == true) {
                        session.messageQueue.failReplyWaiters(context.getString(R.string.chat_page_voice_tool_approval))
                    }
                    // Queue dispatch is pipeline work, not UI work.
                    appScope.launch(Dispatchers.Default) { dispatchNextQueuedMessage(id) }
                },
            ).also {
                _sessionsVersion.value++
                Log.i(TAG, "createSession: $id (total: ${sessions.size + 1})")
                // Read-only accessors never acquire, so this is the only
                // idle check such a session will ever get.
                it.scheduleInitialIdleCheck()
                it.inputPersistJob = watchQueuedInput(it)
            }
        }
    }

    internal fun removeSession(conversationId: Uuid) {
        val session = sessions[conversationId] ?: return
        if (session.isInUse) {
            Log.d(TAG, "removeSession: skipped $conversationId (still in use)")
            return
        }
        if (sessions.remove(conversationId, session)) {
            session.cleanup()
            // Evict the per-conversation mutex so it doesn't accumulate forever.
            // dropSession() already removes it; removeSession() (idle eviction path)
            // was previously missing this cleanup, causing a slow leak on heavy-use
            // sessions where many conversations cycle in and out of memory.
            sessionMutexes.remove(conversationId)
            compactionMutexes.remove(conversationId)
            // Evict the notification id sequence and live-update clock with the session.
            notifications.dropConversationSequence(conversationId)
            rooms.forgetRoomPresence(conversationId)
            if (streamingPersistence.forgetIfIdle(conversationId)) {
                persistenceMutexes.remove(conversationId)
            }
            _sessionsVersion.value++
            Log.i(TAG, "removeSession: $conversationId (remaining: ${sessions.size})")
        }
    }

    /**
     * Force-drop the in-memory session for [conversationId] regardless of refcount /
     * generation status. Used by /new in TelegramBotService to make sure a straggler
     * coroutine writing back to the session can't resurrect the conversation after the
     * user reset it. Safe to call when no session exists — no-op.
     */
    fun dropSession(conversationId: Uuid) {
        val session = sessions.remove(conversationId) ?: return
        session.cleanup()
        sessionMutexes.remove(conversationId)
        compactionMutexes.remove(conversationId)
        streamingPersistence.forget(conversationId)
        persistenceMutexes.remove(conversationId)
        // Evict the notification id sequence and live-update clock with the session.
        notifications.dropConversationSequence(conversationId)
        rooms.forgetRoomPresence(conversationId)
        _sessionsVersion.value++
        Log.i(TAG, "dropSession: $conversationId (remaining: ${sessions.size})")
    }

    // ---- Cancel-aware delete ----

    /** See [DeletedConversationLedger]. */
    internal val deletedConversations = DeletedConversationLedger()

    /** Whether a helper's late result may still go to [conversationId]: it is not deleted and its row is there. */
    internal suspend fun takesLateResults(conversationId: Uuid): Boolean =
        !deletedConversations.isDeleted(conversationId) && conversationRepo.existsConversationById(conversationId)

    /**
     * A deleted chat's stopped turn, which can take a while to finish (a command's grace period).
     * Held until an Undo waits for it, or until it has finished.
     */
    internal val stoppedTurns = ConcurrentHashMap<Uuid, List<Job>>()

    /** An Undo waits (bounded) for the deleted chat's stopped turn while the mark still holds its writes back. */
    private suspend fun awaitStoppedTurn(conversationId: Uuid) {
        val jobs = stoppedTurns.remove(conversationId) ?: return
        withTimeoutOrNull(STOP_JOIN_TIMEOUT_MS) { jobs.forEach { it.join() } }
    }

    private fun markDeletedAndTearDown(conversationId: Uuid) {
        // Mark BEFORE the teardown so even a NonCancellable completion write (which runs
        // after job cancellation) is refused by persistConversationSnapshot.
        deletedConversations.mark(conversationId)
        runCatching {
            // Cancelled here, so "not completed" (a cancelling job is no longer active).
            sessions[conversationId]?.cancelJobs()?.filterNot { it.isCompleted }?.takeIf { it.isNotEmpty() }
                ?.let { jobs ->
                    stoppedTurns[conversationId] = jobs
                    // Let go once they have ended: a delete that is never undone kept them for good.
                    jobs.forEach { job ->
                        job.invokeOnCompletion { if (jobs.all { it.isCompleted }) stoppedTurns.remove(conversationId, jobs) }
                    }
                }
            dropSession(conversationId)
            runCatching { auxJobs.cancelAll(conversationId) }
            runCatching { subAgentRegistry.cancelAllForParent(conversationId.toString()) }
        }.onFailure { Log.w(TAG, "markDeletedAndTearDown failed for $conversationId", it) }
        // What he had queued in a deleted chat must not come back when it is restored or reused.
        steerQueues.remove(conversationId)
        appScope.launch(Dispatchers.IO) {
            runCatching { queuedInputStore.put(conversationId.toString(), null) }
                .onFailure { Log.w(TAG, "clearing the kept queue of deleted $conversationId failed", it) }
        }
    }

    /**
     * Cancel-aware conversation delete. Deleting a conversation while it
     * was generating left the job running: the next stream snapshot re-inserted the row
     * within ~500 ms (persistConversationSnapshot's !exists branch) while tokens kept
     * burning. Tear the session down first and mark the id so no straggler write can
     * resurrect it, then delete the row.
     */
    suspend fun deleteConversation(conversation: Conversation, bin: ChatBinNote? = null) {
        markDeletedAndTearDown(conversation.id)
        endTermuxSessionsOf(listOf(conversation.id.toString()))
        stopResearchOf(listOf(conversation.id))
        val movedTo = try {
            // Join the persistence mutex. The mark stops a
            // straggler snapshot that starts AFTER this point, but a writer already inside
            // persistConversationSnapshot can pass its exists-check before the mark and
            // re-insert the row after the delete. Serializing on the same mutex closes that
            // window (the mutation controller has always done this for edits).
            persistenceMutexFor(conversation.id).withLock {
                conversationRepo.deleteConversation(conversation, bin)
            }
        } catch (e: Throwable) {
            // The mark stops a straggler write from resurrecting a row we
            // are deleting. If the delete itself failed the row is still there, so keeping
            // the mark would turn every later save for this id into a no-op until restart.
            deletedConversations.clear(conversation.id)
            throw e
        }
        movedTo?.let { keepLockOnMovedEntries(mapOf(conversation.id to it)) }
        // Drop the media-spend ledger entry with the row.
        me.rerere.rikkahub.data.ai.media.MediaSpendLedger.clear(conversation.id.toString())
    }

    /** A deleted chat's Termux sessions (an ssh login, a REPL) end with it, off the delete path. */
    private fun endTermuxSessionsOf(conversationIds: List<String>) {
        val sessions = conversationIds.flatMap {
            me.rerere.rikkahub.data.ai.tools.local.TermuxSessionOwners.sessionsOf(it)
        }
        // Its shell state goes too: it can hold what the chat exported.
        val shells = me.rerere.rikkahub.data.ai.tools.local.TermuxChatShell.dirsOf(conversationIds)
        if (sessions.isEmpty() && shells.isEmpty()) return
        appScope.launch(Dispatchers.IO) {
            try {
                me.rerere.rikkahub.data.ai.tools.local.TermuxSessionOwners.killAll(context, sessions)
                me.rerere.rikkahub.data.ai.tools.local.TermuxChatShell.forget(context, shells)
            } catch (e: Exception) {
                Log.w(TAG, "ending a deleted chat's Termux sessions failed", e)
            }
        }
    }

    /**
     * A deleted (or binned) chat's background research stops with it: its running or waiting runs
     * are released (work, notes, checkpoint, paused notification), as a history delete does; the
     * repo purge drops the rows. A deep run kept spending for up to 30 minutes for a chat that
     * was gone.
     */
    private suspend fun stopResearchOf(conversationIds: List<Uuid>) {
        conversationIds.forEach { id ->
            // Best effort: the chat's delete goes ahead whatever happens here.
            val runs = try {
                researchRunDao.forConversation(id.toString())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "research runs of deleted $id unreadable", e)
                emptyList()
            }
            runs.filter {
                it.status == me.rerere.rikkahub.data.db.entity.ResearchRunEntity.STATUS_RUNNING ||
                    it.status == me.rerere.rikkahub.data.db.entity.ResearchRunEntity.STATUS_PLANNED
            }.forEach { run ->
                try {
                    ResearchWork.release(context, researchCheckpoints, run.id)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "stopping research ${run.id} of deleted $id failed", e)
                }
            }
        }
    }

    /**
     * Bulk variant of [deleteConversation] for assistant removal: chat by chat (locked ones too),
     * each torn down, read and deleted on its own, so a long history is never loaded at once. The
     * first chat whose delete fails stops it there: that chat stays, unmarked and able to reply,
     * and so do the ones after it, for the next try.
     */
    suspend fun deleteConversationsOfAssistant(assistantId: Uuid, bin: ChatBinNote? = null) {
        for (id in conversationRepo.conversationIdsOfAssistant(assistantId)) {
            deleteConversation(Conversation(id = id, assistantId = assistantId, messageNodes = emptyList()), bin)
        }
    }

    /**
     * A chat a backup merge wrote back. A mark left by deleting it earlier in this process would
     * drop every message he sends there until a restart; an empty session opened after the delete
     * goes too, so the chat opens as stored.
     */
    fun chatWrittenBack(conversationId: Uuid) {
        if (!deletedConversations.isDeleted(conversationId)) return
        dropSession(conversationId)
        deletedConversations.clear(conversationId)
    }

    /**
     * An older bin entry moved aside under a fresh id (its twin was deleted too) stays locked when
     * its chat was: the lock is kept by id.
     */
    private suspend fun keepLockOnMovedEntries(moved: Map<Uuid, Uuid>) {
        if (moved.isEmpty()) return
        val locked = settingsStore.settingsFlowRaw.first().lockedChatIds.toSet()
        val add = moved.filterKeys { it.toString() in locked }.values.map { it.toString() }
        if (add.isEmpty()) return
        settingsStore.update { it.copy(lockedChatIds = it.lockedChatIds + add.filterNot { id -> id in it.lockedChatIds }) }
    }
    /**
     * Undo path for a delete: the history undo re-inserts the row, but the in-process
     * ledger mark would keep refusing every later save for this id (messages typed after
     * Undo never persisted). Clear the mark under the persistence mutex, then restore.
     *
     * A LIVE session must be restored through its state, not just the row:
     * the UI reads the session flow, so the old DB-only restore was a silent visual no-op
     * (the deleted message never reappeared) and the very next save re-persisted the
     * message-absent state over the restored row. With a live session we merge the
     * snapshot's missing messages onto the CURRENT state (sends landing inside the 6 s
     * undo window survive) and persist via the normal snapshot path. With no session
     * (history / delete-all undo) the row insert is still the whole job.
     */
    suspend fun restoreConversation(conversation: Conversation) {
        // The delete moved the chat's files to the trash; put them back before the row.
        withContext(Dispatchers.IO) { filesManager.restoreChatFiles(conversation.files) }
        // A deleted chat whose row is gone has no session of its own: one there now is an empty
        // one opened after the delete, and the snapshot must not merge onto it. Dropped before the
        // lock (dropSession removes that very mutex). A message undo's chat is never marked deleted.
        awaitStoppedTurn(conversation.id)
        if (deletedConversations.isDeleted(conversation.id) && !conversationRepo.existsConversationById(conversation.id)) {
            dropSession(conversation.id)
        }
        persistenceMutexFor(conversation.id).withLock {
            deletedConversations.clear(conversation.id)
            val session = sessions[conversation.id]
            if (session == null) {
                conversationRepo.insertConversation(conversation)
            } else {
                val merged = session.state.value.mergeRestoredSnapshot(conversation)
                persistConversationSnapshot(conversation.id, merged)
                session.state.value = merged
            }
        }
    }

    /**
     * Brings a chat back from "Recently deleted": under its assistant (or the current one when that
     * assistant is gone), with the room members and folder that still exist. Returns the id it is
     * back under, or null when it is no longer in the bin.
     */
    suspend fun restoreFromBin(conversationId: Uuid): Uuid? {
        // An Undo right after a delete mid-reply: the stopped turn ends first, or it could write an
        // empty-header copy over the chat once the mark is cleared.
        awaitStoppedTurn(conversationId)
        val header = conversationRepo.binHeader(conversationId) ?: return null
        val settings = settingsStore.settingsFlowRaw.first()
        val assistants = settings.assistants.map { it.id }.toSet()
        // Folders belong to an assistant: one of a deleted assistant's does not carry over.
        val folders = if (header.folderId != null && header.assistantId in assistants) {
            folderRepository.getFoldersOfAssistant(header.assistantId).first().map { it.id }.toSet()
        } else {
            emptySet()
        }
        val rehomed = rehomeRestoredChat(header, assistants, settings.getCurrentAssistant().id, folders)
        // An empty session a ghost screen opened must not save over it. Dropped before the lock
        // (dropSession removes that very mutex) and while the id is still marked deleted; a live
        // twin's session is left alone (the chat then comes back beside it).
        if (!conversationRepo.existsConversationById(conversationId)) dropSession(conversationId)
        val restored = persistenceMutexFor(conversationId).withLock {
            deletedConversations.clear(conversationId)
            conversationRepo.restoreFromBin(conversationId, rehomed)
        } ?: return null
        // Back beside a live chat under a fresh id: a locked chat stays locked.
        if (restored != conversationId && conversationId.toString() in settings.lockedChatIds) {
            settingsStore.update { if (restored.toString() in it.lockedChatIds) it else it.copy(lockedChatIds = it.lockedChatIds + restored.toString()) }
        }
        // A video still rendering at the provider is polled again, as the start-up sweep would.
        try {
            conversationRepo.unfinishedVideoTasks(restored).forEach { me.rerere.rikkahub.videogen.VideoGenPollWorker.enqueue(context, it) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "the restored chat's videos are polled at the next start instead", e)
        }
        return restored
    }

    /** "Delete forever": the entry and the files only it used go; a lock on a chat that is gone goes too. */
    suspend fun deleteFromBinForever(conversationId: Uuid) {
        conversationRepo.forgetBinEntry(conversationId, dropFiles = true)
        unlockGone(listOf(conversationId))
    }

    /** Deletes for good the "Recently deleted" chats older than 30 days. Returns how many went. */
    suspend fun pruneChatBin(nowMs: Long = System.currentTimeMillis()): Int {
        val expired = conversationRepo.expiredBinIds(nowMs)
        val pruned = expired.filter { id ->
            try {
                conversationRepo.forgetBinEntry(id, dropFiles = true)
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "pruning binned chat $id failed", e)
                false
            }
        }
        if (pruned.isNotEmpty()) unlockGone(pruned)
        return pruned.size
    }

    /**
     * Removes the locks of [ids] that no live chat holds. Read from the stored list, not the
     * in-memory mirror: in a process the worker started, the mirror can still be empty.
     */
    private suspend fun unlockGone(ids: List<Uuid>) {
        val locked = settingsStore.settingsFlowRaw.first().lockedChatIds.toSet()
        val gone = ids.map { it.toString() }
            .filter { it in locked && !conversationRepo.existsConversationById(Uuid.parse(it)) }
            .toSet()
        if (gone.isEmpty()) return
        settingsStore.update { it.copy(lockedChatIds = it.lockedChatIds - gone) }
    }

    // ---- 引用管理 ----

    /** Holds the chat's session; the one held is returned for [releaseConversationReference]. */
    fun addConversationReference(conversationId: Uuid): ConversationSession =
        getOrCreateSession(conversationId).also { it.acquire() }

    fun removeConversationReference(conversationId: Uuid) {
        sessions[conversationId]?.release()
    }

    /**
     * Lets go of [session] only while it is still its chat's session. A delete drops the session,
     * and a later one for the same id belongs to someone else: releasing that one could close it.
     */
    fun releaseConversationReference(session: ConversationSession) {
        if (sessions[session.id] === session) session.release()
    }

    private fun launchWithConversationReference(
        conversationId: Uuid,
        block: suspend () -> Unit
    ): Job = appScope.launch {
        // Let go of the session taken here only: a delete meanwhile may have put a newer one in its place.
        val held = addConversationReference(conversationId)
        try {
            block()
        } finally {
            releaseConversationReference(held)
        }
    }

    /**
     * Like [launchWithConversationReference], but goes through [auxJobs] so launching this
     * [kind] for [conversationId] again cancels-and-replaces the previous one (memory work excepted),
     * and a new main generation stops that conversation's helpers via [AuxJobRegistry.cancelForNewTurn].
     */
    internal fun launchAuxJob(
        conversationId: Uuid,
        kind: AuxJobKind,
        block: suspend () -> Unit,
    ): Job = auxJobs.launch(appScope, conversationId, kind) {
        val held = addConversationReference(conversationId)
        try {
            block()
        } finally {
            releaseConversationReference(held)
        }
    }

    // ---- 对话状态访问 ----

    fun getConversationFlow(conversationId: Uuid): StateFlow<Conversation> {
        return getOrCreateSession(conversationId).state
    }

    /** True once this chat's saved messages were read, so an empty chat is really empty. */
    fun getConversationLoadedFlow(conversationId: Uuid): StateFlow<Boolean> =
        getOrCreateSession(conversationId).loaded

    fun getGenerationJobStateFlow(conversationId: Uuid): Flow<Job?> {
        val session = sessions[conversationId] ?: return flowOf(null)
        return session.generationJob
    }

    /**
     * True while a turn runs in the chat. A move to another assistant waits for it, on the phone and
     * from the web alike: the running turn writes its own copies of the messages back by id, and with
     * them the old assistant's context blocks the move dropped (see Conversation.movedToAssistant).
     */
    fun isGenerating(conversationId: Uuid): Boolean = sessions[conversationId]?.isGenerating == true

    fun getProcessingStatusFlow(conversationId: Uuid): StateFlow<String?> {
        return getOrCreateSession(conversationId).processingStatus
    }

    fun getConversationJobs(): Flow<Map<Uuid, Job?>> {
        return _sessionsVersion.flatMapLatest {
            val currentSessions = sessions.values.toList()
            if (currentSessions.isEmpty()) {
                flowOf(emptyMap())
            } else {
                combine(currentSessions.map { s ->
                    s.generationJob.map { job -> s.id to job }
                }) { pairs ->
                    pairs.filter { it.second != null }.toMap()
                }
            }
        }
    }

    /**
     * U1 - every chat whose newest reply waits on the owner (a step to approve, a question to
     * answer), newest first: the lane in the chat header, the drawer's rings and Today's first
     * section. Rechecked when a loaded chat's waiting calls change, a chat starts or stops
     * working, or the app comes to the front; chats not loaded are read from the database.
     */
    @OptIn(FlowPreview::class)
    val waitingOnOwner: StateFlow<List<WaitingOnOwner>> by lazy {
        val livePending = _sessionsVersion.flatMapLatest {
            val current = sessions.values.toList()
            if (current.isEmpty()) {
                flowOf(emptyList())
            } else {
                combine(current.map { session ->
                    session.state
                        .map { c -> pendingCallIds(c.messageNodes.lastOrNull()?.currentMessage?.parts) }
                        .distinctUntilChanged()
                }) { it.toList() }
            }
        }.distinctUntilChanged()
        combine(livePending, getConversationJobs().map { it.keys }, isForeground) { _, _, _ -> Unit }
            .debounce(WAITING_RECHECK_MS)
            .mapLatest { collectWaitingOnOwner() }
            .flowOn(Dispatchers.IO)
            .stateIn(appScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    }

    private suspend fun collectWaitingOnOwner(): List<WaitingOnOwner> {
        val stored = runCatching { conversationRepo.getConversationIdsWithPendingTool() }
            .onFailure { Log.w(TAG, "waiting chats unreadable", it) }
            .getOrDefault(emptyList())
            .mapNotNull { raw ->
                runCatching { Uuid.parse(raw) }
                    .onFailure { Log.w(TAG, "bad waiting chat id $raw") }
                    .getOrNull()
            }
        val live = sessions.values.filter { it.loaded.value }.map { it.id }
        return (live + stored).distinct().mapNotNull { id ->
            if (me.rerere.rikkahub.data.ai.tools.HeadlessConversations.isHeadless(id)) return@mapNotNull null
            val session = sessions[id]
            // Working again (an answer resumed it): it no longer waits.
            if (session?.generationJob?.value != null) return@mapNotNull null
            val conversation = if (session != null && session.loaded.value) {
                session.state.value
            } else {
                runCatching { conversationRepo.getConversationById(id) }
                    .onFailure { Log.w(TAG, "waiting chat $id unreadable", it) }
                    .getOrNull()
            } ?: return@mapNotNull null
            waitingIn(
                id,
                conversation.title,
                conversation.updateAt.toEpochMilli(),
                conversation.messageNodes.lastOrNull()?.currentMessage?.parts,
            )
        }.sortedByDescending { it.updatedAtMs }
    }

    internal fun launchGenerationJob(
        conversationId: Uuid,
        keepAliveInBackground: Boolean = true,
        block: suspend () -> Unit,
    ): Job {
        if (!keepAliveInBackground) return appScope.launch(start = CoroutineStart.LAZY) { block() }

        val releaseForegroundWork = foregroundWorkTracker.acquire()
        return appScope.launch(start = CoroutineStart.LAZY) {
            try {
                awaitForegroundWorkReady()
                block()
            } finally {
                releaseForegroundWork()
            }
        }.also { job ->
            // A job cancelled before it ever ran skips its finally: the hold (and the foreground
            // service with its wake lock) leaked until the lock's timeout.
            job.invokeOnCompletion { releaseForegroundWork() }
        }
    }


    // ---- 初始化对话 ----

    /**
     * [restoreQueuedInput]: the chat screen opened it, so what he queued before the process died
     * comes back, held until his Resume. A headless open (cron, Telegram, a sub-agent) does not
     * restore.
     */
    suspend fun initializeConversation(
        conversationId: Uuid,
        selectAssistant: Boolean = false,
        restoreQueuedInput: Boolean = false,
        /** A brand-new chat starts under this assistant (the web companion's own pick); null = the current one. */
        newChatAssistantId: Uuid? = null,
    ) {
        val session = getOrCreateSession(conversationId) // 确保 session 存在
        try {
            val conversation = conversationRepo.getConversationById(conversationId)
            if (conversation != null) {
                // A live generation owns the session state. The row loaded
                // here can be up to one streaming-snapshot interval stale; applying it dropped
                // the in-flight text, and checkFilesDelete then treated attachments the live
                // turn still references as removed. An in-memory row newer than the loaded
                // snapshot means a save has not been flushed yet - keep it for the same reason.
                if (shouldApplyLoadedConversation(
                        sessionIsGenerating = session.isGenerating,
                        liveUpdateAt = session.state.value.updateAt,
                        loadedUpdateAt = conversation.updateAt,
                        // A session nobody has written to yet is a placeholder,
                        // not a live edit: its updateAt is Instant.now() and would otherwise beat
                        // the stored row and blank the chat.
                        liveIsPlaceholder = session.state.value.messageNodes.isEmpty(),
                    )
                ) {
                    mutations.updateConversation(conversationId, conversation)
                    selectAssistantOnOpen(selectAssistant, conversation.assistantId, settingsStore)
                }
            } else {
                // A send can race this asynchronous initialization for a brand-new conversation.
                // Once the session already contains a user message, never replace it with the
                // assistant preset that was computed from the stale empty snapshot.
                if (getConversationFlow(conversationId).value.messageNodes.isNotEmpty()) return
                // Nor a new chat already set up here, or one with a send under way: the web
                // companion's first message sets the chat's assistant, model and injections and
                // answers before its turn has written anything, and the stream the browser opens
                // next rebuilt the chat under the phone's assistant, dropping all three.
                if (!newChatSetUp(session)) {
                    // 新建对话, 并添加预设消息
                    val currentSettings = settingsStore.settingsFlowRaw.first()
                    val assistant = newChatAssistantId?.let { currentSettings.getAssistantById(it) }
                        ?: currentSettings.getCurrentAssistant()
                    val newConversation = Conversation.ofId(
                        id = conversationId,
                        assistantId = assistant.id,
                        messages = assistant.presetMessages.map { it.toMessageNode() },
                        newConversation = true
                    )
                    mutations.updateConversation(conversationId, newConversation)
                }
            }
            repairDanglingGenerationArtifacts(conversationId)
            if (restoreQueuedInput) restoreQueuedInput(conversationId, session)
        } finally {
            // The chat screen waits for this before it may show the empty-chat greeting.
            session.loaded.value = true
        }
    }

    /**
     * Each session saves its queue (debounced) once its kept input was restored; the first state
     * is the empty one it starts with, not a change.
     */
    @OptIn(FlowPreview::class)
    private fun watchQueuedInput(session: ConversationSession): Job =
        appScope.launch(Dispatchers.Default) {
            session.messageQueue.state.drop(1).debounce(QUEUED_INPUT_SAVE_DEBOUNCE_MS).collect {
                persistQueuedInput(session.id)
            }
        }

    /**
     * Saves [conversationId]'s queue and steer notes as they are when the write runs. A chat
     * deleted by then writes nothing back (null drops the entry): checked before the launch only,
     * a delete in between let this late save bring the deleted chat's queue back.
     */
    internal fun persistQueuedInput(conversationId: Uuid) {
        val session = sessions[conversationId] ?: return
        if (!session.inputRestored.get()) return
        val current = {
            if (deletedConversations.isDeleted(conversationId)) {
                null
            } else {
                val notes = steerQueues[conversationId]?.toList().orEmpty()
                persistableInput(
                    session.messageQueue.state.value.messages,
                    notes.map { it.text },
                    System.currentTimeMillis(),
                    steerFromWeb = notes.any { it.fromWeb },
                )
            }
        }
        appScope.launch(Dispatchers.IO) {
            runCatching { queuedInputStore.put(conversationId.toString(), current) }
                .onFailure { Log.w(TAG, "saving the queue of $conversationId failed", it) }
            noticeQueuedInputSetAside(conversationId)
        }
    }

    /** Tells him once, in [conversationId], that the kept queue could not be read and was set aside. */
    private fun noticeQueuedInputSetAside(conversationId: Uuid) {
        if (!queuedInputStore.consumeMovedAside()) return
        addError(
            IllegalStateException(context.getString(R.string.chat_page_queue_state_unreadable)),
            conversationId,
            origin = ChatErrorOrigin.WARNING,
        )
    }

    /**
     * Brings back, once per session, what he queued before the process died: the messages, then
     * the steer notes as one message, all held by their mark (they never send on their own; the
     * queue is not paused, so anything sent meanwhile is answered), with a line saying Resume
     * sends them. The take and the enqueue run together, not cancellable: the chat screen closing
     * once take() committed left the kept messages gone from disk and never queued.
     */
    private suspend fun restoreQueuedInput(conversationId: Uuid, session: ConversationSession) {
        if (!session.inputRestored.compareAndSet(false, true)) return
        withContext(NonCancellable) { restoreTakenInput(conversationId, session) }
    }

    private suspend fun restoreTakenInput(conversationId: Uuid, session: ConversationSession) {
        val kept = try {
            queuedInputStore.take(conversationId.toString())
        } catch (e: CancellationException) {
            session.inputRestored.set(false)
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "the kept queue of $conversationId is unreadable", e)
            null
        }
        noticeQueuedInputSetAside(conversationId)
        val restoredInput = kept?.let(::restoredInput)
        val restored = restoredInput?.messages.orEmpty()
        if (restored.isNotEmpty()) {
            synchronized(session) {
                // Held by their mark (takeNext passes them over), not by pausing the queue: a pause
                // kept Telegram and the web page, which have no Resume, waiting with no answer.
                restored.forEach { m ->
                    session.messageQueue.enqueue(
                        parts = m.parts,
                        answer = m.answer,
                        researchDepth = m.researchDepth,
                        replyTo = m.replyTo,
                        whisper = m.whisper,
                        hearOut = m.hearOut,
                        replyToMessage = m.replyToMessage,
                        restored = true,
                        webTurn = m.webTurn,
                    )
                }
            }
            Log.i(TAG, "restoreQueuedInput: ${restored.size} kept message(s) back in $conversationId, held for Resume")
            addError(
                IllegalStateException(
                    context.resources.getQuantityString(R.plurals.chat_page_queue_restored, restored.size, restored.size),
                ),
                conversationId,
                origin = ChatErrorOrigin.WARNING,
            )
        }
        // A message that no longer reads back was left out whole, never sent without its attachment: say so.
        val unreadable = restoredInput?.unreadable ?: 0
        if (unreadable > 0) {
            addError(
                IllegalStateException(
                    context.resources.getQuantityString(R.plurals.chat_page_queue_restore_unreadable, unreadable, unreadable),
                ),
                conversationId,
                origin = ChatErrorOrigin.WARNING,
            )
        }
        // take() removed the kept copy: write the queue back at once instead of after the debounce.
        persistQueuedInput(conversationId)
    }

    // ---- 发送消息 ----

    fun getMessageQueueFlow(conversationId: Uuid): StateFlow<MessageQueueState> =
        getOrCreateSession(conversationId).messageQueue.state

    /** The chat's queue, or null when the chat has no session (none is opened). */
    internal fun queueState(conversationId: Uuid): MessageQueueState? = sessions[conversationId]?.messageQueue?.state?.value

    /**
     * Takes back the queued message of [ticket] that never started (a cron run waiting behind a
     * parked approval or a paused queue); the ticket ends. False when it is not queued (it ran, or
     * the chat has no session); no session is opened.
     */
    internal fun withdrawQueued(conversationId: Uuid, ticket: TurnTicket): Boolean {
        val queue = sessions[conversationId]?.messageQueue ?: return false
        val queued = queue.state.value.messages.firstOrNull { it.ticket === ticket } ?: return false
        val removed = queue.remove(queued.id) ?: return false
        cleanupQueuedAttachments(removed)
        return true
    }

    fun removeQueuedMessage(conversationId: Uuid, messageId: Uuid) {
        sessions[conversationId]?.messageQueue?.remove(messageId)?.let(::cleanupQueuedAttachments)
        dispatchNextQueuedMessage(conversationId)
    }

    fun beginEditQueuedMessage(conversationId: Uuid, messageId: Uuid): QueuedMessage? =
        sessions[conversationId]?.messageQueue?.beginEdit(messageId)

    fun finishEditQueuedMessage(
        conversationId: Uuid,
        messageId: Uuid,
        parts: List<UIMessagePart>? = null
    ) {
        sessions[conversationId]?.messageQueue?.finishEdit(messageId, parts)
            ?.let(::cleanupQueuedAttachments)
        dispatchNextQueuedMessage(conversationId)
    }

    private fun cleanupQueuedAttachments(previous: QueuedMessage) {
        val candidates = previous.parts.localFileUrls()
        if (candidates.isEmpty()) return
        appScope.launch {
            try {
                // 未打开的会话及未选中的分支也可能引用同一附件。
                val persistedReferences = conversationRepo.referencedFileUrls(candidates)
                // 数据库查询挂起期间队列可能已推进，删除前重新读取内存引用。
                val currentSessions = sessions.values.toList()
                val unusedFiles = unreferencedQueuedAttachmentUrls(
                    previous = previous,
                    conversations = currentSessions.map { it.state.value },
                    pendingMessages = currentSessions.flatMap {
                        it.messageQueue.state.value.messages + listOfNotNull(it.submittingMessage)
                    },
                ) - persistedReferences
                if (unusedFiles.isNotEmpty()) {
                    filesManager.deleteChatFiles(unusedFiles.map { it.toUri() })
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                // 无法确认引用时保留文件，避免误删。
                Log.w(TAG, "Failed to clean queued attachments", e)
            }
        }
    }

    /** His Resume: releases the messages kept from before the app closed, then resumes the queue. */
    fun resumeMessageQueue(conversationId: Uuid) {
        sessions[conversationId]?.messageQueue?.let { queue ->
            queue.releaseRestored()
            queue.resume()
        }
        dispatchNextQueuedMessage(conversationId)
    }

    fun sendMessage(
        conversationId: Uuid,
        content: List<UIMessagePart>,
        answer: Boolean = true,
        researchDepth: String? = null,
        /** Set when the app itself writes this message to drive a run: the chat hides it. */
        appOrigin: String? = null,
        /** Rooms: the member whose message this answers. */
        replyTo: Uuid? = null,
        /** Rooms: only [replyTo] sees this message (and its answer). */
        whisper: Boolean = false,
        /** Follows this message's own turn (see [sendMessageForTurn]). */
        ticket: TurnTicket? = null,
        /** Rooms: "Hear X out": [replyTo] makes its case first, then each other member answers it. */
        hearOut: Boolean = false,
        /** Rooms: the message of [replyTo] he replied to (a swipe-reply); null = her latest. */
        replyToMessage: Uuid? = null,
        /**
         * He sent this himself (typed in the app or on Telegram, a reply under a notification, his
         * Continue tap under a finished Termux command): it clears a web turn's mark
         * ([WebCompanionTurns]). A report coming back (a sub-agent, an automation, a job) leaves it.
         */
        ownerTyped: Boolean = false,
        /** Someone else wrote it (a group's Telegram chat): see [QueuedMessage.notPresent]. */
        notPresent: Boolean = false,
        /** Who that someone else is: see [QueuedMessage.senderName]. */
        senderName: String? = null,
        /** Sent from the web companion: its turn is the browser's when it is sent ([QueuedMessage.webTurn]). */
        webTurn: Boolean = false,
    ) {
        if (content.isEmptyInputMessage()) {
            ticket?.drop()
            return
        }
        // A chat he deleted gets no new turn: a helper's or a team's result arriving after the
        // delete started a full reply, with tools, in a chat that was gone. The mark lives in memory
        // only, so a new chat is never refused.
        if (deletedConversations.isDeleted(conversationId)) {
            Log.i(TAG, "sendMessage: $conversationId was deleted; the message is dropped")
            ticket?.drop()
            return
        }
        // His own words: YOLO reaches this chat's turns again.
        if (ownerTyped) WebCompanionTurns.clear(conversationId)
        val session = getOrCreateSession(conversationId)
        // A background worker's report: not his word, so it never cuts in on a room's round; it
        // waits its turn in the queue and goes back to the member that sent the worker.
        val workerResult = content.any { it is UIMessagePart.SubAgentResult }
        // A whisper is for one member: it waits in the queue for the round on his last message
        // instead of cutting it short (the others' replies to that message would be dropped), and
        // posts below that round's replies, so no turn of the old round sees it and its own round
        // sees them all.
        val whispered = whisper && replyTo != null
        synchronized(session) {
            // Messages kept from before the app closed are held until his Resume and do not count.
            val waiting = session.messageQueue.state.value.messages.filterNot { it.restored }
            if (shouldResumeQueueOnSend(waiting.isEmpty(), appOrigin, workerResult)) {
                session.messageQueue.resume()
            }
            // A chat room while a round runs: his message shows and is saved at once, as in any
            // chat. His cut-in drops the members that have shown nothing (a quick burst then merges
            // into one round), and the next round starts the moment this one settles.
            // Someone else's message never joins his round at once: it runs as its own queued turn.
            if (!workerResult && !whispered && !notPresent && postsAtOnce(session, appOrigin, ticket, answer)) {
                postRoomFollowUp(session, content, researchDepth, replyTo, whisper, hearOut, replyToMessage)
                roomParallel.interrupt(conversationId, roundActive = true)
                return
            }
            session.messageQueue.enqueue(
                content, answer, researchDepth = researchDepth, appOrigin = appOrigin, replyTo = replyTo, whisper = whisper,
                ticket = ticket, hearOut = hearOut, replyToMessage = replyToMessage, notPresent = notPresent,
                senderName = senderName, webTurn = webTurn, ownerTyped = ownerTyped,
            )
            // Rooms: the owner wins. Hand-offs and members not yet started are dropped (those
            // writing finish), and approvals still waiting in the room are closed, so the new
            // message is never held behind an approval card.
            val state = session.state.value
            if (appOrigin == null && !workerResult && !whispered && state.roomMode.isRoom) {
                roomParallel.interrupt(conversationId, roundActive = session.getJob() != null)
            }
            dispatchNextQueuedMessage(conversationId)
        }
    }

    /**
     * A plain message he types into a chat room while its round runs, with nothing of his queued
     * before it (a kept message or a helper's result waiting its turn does not count).
     */
    private fun postsAtOnce(session: ConversationSession, appOrigin: String?, ticket: TurnTicket?, answer: Boolean): Boolean {
        val state = session.state.value
        val queue = session.messageQueue.state.value
        return appOrigin == null && ticket == null && answer && session.getJob() != null &&
            state.roomMode.isRoom &&
            state.roomConfig.kindOf() == me.rerere.rikkahub.room.RoomKind.SOCIAL &&
            !queue.paused && queue.messages.none { !it.restored && it.parts.none { p -> p is UIMessagePart.SubAgentResult } }
    }

    /** His chat-room follow-up into the conversation now (the queue never holds it) and saved. */
    private fun postRoomFollowUp(
        session: ConversationSession,
        content: List<UIMessagePart>,
        researchDepth: String?,
        replyTo: Uuid?,
        whisper: Boolean,
        hearOut: Boolean,
        replyToMessage: Uuid?,
    ) {
        val conversationId = session.id
        val settings = settingsStore.settingsFlow.value
        val current = session.state.value
        val assistant = settings.getAssistantById(current.assistantId) ?: settings.getCurrentAssistant()
        val whispered = whisper && replyTo != null
        val message = UIMessage(
            role = MessageRole.USER,
            parts = preprocessUserInputParts(content, assistant),
            researchDepth = researchDepth,
            annotations = listOfNotNull(
                me.rerere.rikkahub.room.RoomProjection.ownerTag(
                    replyTo,
                    whispered,
                    hearOut && replyTo != null && !whispered,
                    replyToMessage?.takeIf { replyTo != null && !whispered },
                ),
            ),
        )
        updateConversationState(conversationId) { it.copy(messageNodes = it.messageNodes + message.toMessageNode()) }
        session.roomFollowUp = true
        appScope.launch {
            try {
                saveLiveState(conversationId)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.w(TAG, "room follow-up: saving it failed; the round saves it again", e)
            }
        }
    }

    /** The round for his chat-room follow-up, already in the chat: it answers the chat as it is now. */
    private fun runRoomFollowUp(session: ConversationSession): Job {
        val conversationId = session.id
        val job = launchGenerationJob(conversationId) {
            try {
                // Taken with the mark, under the session's lock: a message he posts before this is in
                // this round's chat, one he posts after it marks a round of its own.
                val conversation = synchronized(session) {
                    session.roomFollowUp = false
                    session.state.value
                }
                roomRound.runIfRoom(conversationId, conversation)
                _generationDoneFlow.emit(TurnDone(conversationId, conversation.lastReplyMark(), startedInApp = true))
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                session.messageQueue.pause()
                addError(e, conversationId, title = context.getString(R.string.error_title_send_message), origin = ChatErrorOrigin.REPLY)
            }
        }
        beginMainGeneration(conversationId)
        session.setJob(job)
        return job
    }

    /**
     * [sendMessage] for a sender that follows its own turn. Waiting on "any generation job" and
     * counting rows (what Telegram did) picks up whatever else runs in the chat: in a room the
     * app is also using, a Telegram message queued behind an app round relayed that round's
     * replies as its own answer.
     */
    fun sendMessageForTurn(
        conversationId: Uuid,
        content: List<UIMessagePart>,
        appOrigin: String? = null,
        ownerTyped: Boolean = false,
        /** Someone else wrote it (a group's Telegram chat): see [QueuedMessage.notPresent]. */
        notPresent: Boolean = false,
        /** Their Telegram name: see [QueuedMessage.senderName]. */
        senderName: String? = null,
        /** Made by the sender beforehand when it must know the message's state from the start. */
        ticket: TurnTicket = TurnTicket(),
    ): TurnTicket = ticket.also {
        sendMessage(
            conversationId, content, appOrigin = appOrigin, ticket = ticket, ownerTyped = ownerTyped,
            notPresent = notPresent, senderName = senderName,
        )
    }

    /** Enqueue immediately; the result belongs to this item even after edits or later turns. */
    fun enqueueVoiceMessage(conversationId: Uuid, text: String): Deferred<String?> {
        val session = getOrCreateSession(conversationId)
        val reply = CompletableDeferred<String?>()
        synchronized(session) {
            check(text.isNotBlank()) { context.getString(R.string.chat_page_voice_empty) }
            // Messages kept from before the app closed wait for his Resume on their own mark: they
            // neither block his voice nor go out with it.
            val waiting = session.messageQueue.state.value.messages.filterNot { it.restored }
            check(!session.messageQueue.state.value.paused || waiting.isEmpty()) {
                context.getString(R.string.chat_page_voice_resume_queue)
            }
            check(session.state.value.currentMessages.none { message ->
                message.parts.any { it is UIMessagePart.Tool && it.isPending }
            }) { context.getString(R.string.chat_page_voice_tools_before_resume) }
            if (waiting.isEmpty()) session.messageQueue.resume()
            // His spoken words in the app clear a web turn's mark like his typed ones.
            WebCompanionTurns.clear(conversationId)
            session.messageQueue.enqueue(listOf(UIMessagePart.Text(text)), reply = reply, ownerTyped = true)
            dispatchNextQueuedMessage(conversationId)
        }
        return reply
    }

    internal fun dispatchNextQueuedMessage(conversationId: Uuid): Job? {
        val session = sessions[conversationId] ?: return null
        synchronized(session) {
            if (session.getJob() != null) return null
            val state = session.state.value
            val parked = state.currentMessages.any { message ->
                message.parts.any { it is UIMessagePart.Tool && it.isPending }
            }
            if (parked) {
                // Rooms: the owner wins. His queued message closes approvals still waiting in the
                // room instead of waiting behind them (once; a failed repair leaves them). A message
                // kept from before the app closed is not his new word: it waits for his Resume. Nor
                // is a worker's result.
                val ownerWaiting = session.roomFollowUp ||
                    session.messageQueue.state.value.messages.any { m ->
                        m.appOrigin == null && !m.restored && m.parts.none { it is UIMessagePart.SubAgentResult }
                    }
                if (ownerWaiting && state.roomMode.isRoom && roomRepairing.add(conversationId)) {
                    appScope.launch {
                        try {
                            approval.repairPendingTools(conversationId)
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            Log.w(TAG, "room: closing parked approvals failed", e)
                        } finally {
                            dispatchNextQueuedMessage(conversationId)
                            roomRepairing.remove(conversationId)
                        }
                    }
                }
                // A pending tool approval is still part of the current turn.
                return null
            }
            // His chat-room follow-up is already in the chat: its round goes before anything queued.
            if (session.roomFollowUp && !session.messageQueue.state.value.paused) return runRoomFollowUp(session)
            val next = session.messageQueue.takeNext() ?: return null
            // Whose turn it is goes with the message: one from the browser stays the browser's
            // (no YOLO) even when he typed on the phone while it waited; his own gives YOLO back.
            if (next.webTurn) WebCompanionTurns.mark(conversationId) else if (next.ownerTyped) WebCompanionTurns.clear(conversationId)
            session.submittingMessage = next
            return sendQueuedMessage(session, next)
        }
    }

    /**
     * A chat the start-up sweep marked as an interrupted run is in use again: forget the mark so it
     * never reaches the 7-day delete, and take "[Interrupted]" back off the title.
     */
    private suspend fun releaseInterruptedMark(conversationId: Uuid, title: String) {
        if (!OrphanedHeadlessRuns.clear(conversationId)) return
        if (!title.startsWith(me.rerere.rikkahub.INTERRUPTED_TITLE_PREFIX)) return
        runCatching {
            renameConversation(conversationId, title.removePrefix(me.rerere.rikkahub.INTERRUPTED_TITLE_PREFIX).trimStart())
        }.onFailure { Log.w(TAG, "restoring the title of $conversationId failed", it) }
    }

    private fun sendQueuedMessage(session: ConversationSession, queued: QueuedMessage): Job {
        val conversationId = session.id
        val content = queued.parts
        val answer = queued.answer
        val job = launchGenerationJob(
            conversationId = conversationId,
            keepAliveInBackground = answer,
        ) {
            queued.ticket?.started?.complete(Unit)
            // A message the app wrote (the room standup, a job's or a worker's turn), or one someone
            // else wrote (a group's Telegram chat), is not his: he is not present for this turn, so
            // My servers, web_fetch writes and keys stay off for exactly its job.
            val appTurn = queued.appOrigin != null || queued.notPresent
            if (appTurn) me.rerere.rikkahub.data.ai.tools.HeadlessConversations.beginAppTurn(conversationId)
            try {
                // Hydrate FIRST, then repair: the repair passes read the conversation, and on
                // a cold/headless sender an unhydrated session made them no-ops - the stale
                // Approved ghost they exist to close survived exactly for those senders.
                // The chat screen can be recreated before its asynchronous initialization
                // finishes; loading the durable conversation before taking the snapshot keeps
                // the new user message from being appended to an empty in-memory session.
                prepareHeadlessConversation(conversationId)
                val currentConversation = session.state.value
                // What this turn starts from, for whoever relays its reply (TurnDone).
                val replyBefore = currentConversation.lastReplyMark()
                // A report coming back (a helper's result, an app-driven turn) belongs to the turn
                // that set it off; a person's message starts a turn of its own: his in the app, or
                // someone's in the chat's Telegram group (notPresent).
                val report = queued.appOrigin != null || content.any { it is UIMessagePart.SubAgentResult }
                val startedInApp = if (report) session.turnStartedInApp else !queued.notPresent
                if (!report) session.turnStartedInApp = startedInApp
                // Resolve the assistant from the conversation's own assistantId, not the
                // global current-assistant pointer — otherwise switching assistants mid-
                // generation makes one conversation preprocess input with another's config.
                val settings = me.rerere.rikkahub.data.datastore.loadedSettings(settingsStore.settingsFlow)
                val assistant = settings.getAssistantById(currentConversation.assistantId)
                    ?: settings.getCurrentAssistant()
                val processedContent = preprocessUserInputParts(content, assistant)

                // 添加消息到列表
                val withUser = currentConversation.copy(
                    messageNodes = currentConversation.messageNodes + UIMessage(
                        role = MessageRole.USER,
                        parts = processedContent,
                        researchDepth = queued.researchDepth,
                        appOrigin = queued.appOrigin,
                        annotations = listOfNotNull(
                            me.rerere.rikkahub.room.RoomProjection.ownerTag(queued.replyTo, queued.whisper, queued.hearOut, queued.replyToMessage),
                            // Someone else's message keeps their name (a room shows it under it).
                            queued.senderName?.let { me.rerere.ai.ui.UIMessageAnnotation.Sender(it) },
                        ),
                    ).toMessageNode(),
                )
                queued.ticket?.userMessageId = withUser.messageNodes.last().currentMessage.id
                saveConversation(conversationId, withUser)
                queued.ticket?.let { ticket -> ticket.userMessageId?.let(ticket.saved::complete) }
                session.submittingMessage = null
                releaseInterruptedMark(conversationId, withUser.title)

                // Phase 16 — fast-path router. If the assistant has it enabled and the user's
                // message matches a deterministic intent, run the matching tool and inject the
                // result as a synthetic assistant message — skipping the LLM entirely.
                // Conservative: any match failure (tool throws, no result) falls back to the
                // normal LLM path. Headless conversations and non-text messages are skipped.
                val routedHandled = if (answer)
                    tryFastPathRoute(conversationId, processedContent, withUser, assistant)
                else false

                // 开始补全 — only if router didn't handle the turn
                if (answer && !routedHandled) {
                    // audit/rooms P3 - a room conversation runs a round instead of one turn.
                    // The controller refuses non-rooms, headless senders and single-member
                    // rosters, so a plain chat and a cron job both keep the old path.
                    val ranRound = roomRound.runIfRoom(conversationId, withUser)
                    if (!ranRound) {
                        handleMessageComplete(conversationId, TurnAttempt(turnDeadlineMs = longTaskDeadline(conversationId)))
                        // Voice waits on its reply, so a long task does not run under it.
                        if (queued.reply == null) continueLongTask(conversationId)
                    }
                }

                queued.reply?.completeWith(runCatching {
                    val messages = session.state.value.currentMessages
                    check(!session.messageQueue.state.value.paused) { context.getString(R.string.chat_page_voice_generation_failed) }
                    check(messages.none { message -> message.parts.any { it is UIMessagePart.Tool && it.isPending } }) {
                        context.getString(R.string.chat_page_voice_tool_approval)
                    }
                    val previousIds = currentConversation.currentMessages.map { it.id }.toSet()
                    messages.filter { it.id !in previousIds && it.role == MessageRole.ASSISTANT }
                        .joinToString("\n") { it.toText() }
                })
                // Voice owns playback, including when its observer has already left the page.
                // The ordinary autoplay collector must not read a late voice reply again.
                if (queued.reply == null) _generationDoneFlow.emit(TurnDone(conversationId, replyBefore, startedInApp = startedInApp))
            } catch (e: Exception) {
                queued.reply?.completeExceptionally(e)
                e.printStackTrace()
                if (e is CancellationException) throw e
                endLongTaskOnFailure(conversationId)
                session.messageQueue.pause()
                addError(e, conversationId, title = context.getString(R.string.error_title_send_message), origin = ChatErrorOrigin.REPLY)
            } finally {
                if (appTurn) me.rerere.rikkahub.data.ai.tools.HeadlessConversations.endAppTurn(conversationId)
            }
        }
        job.invokeOnCompletion { cause ->
            if (cause != null) queued.reply?.completeExceptionally(cause)
            val neverPersisted = synchronized(session) {
                val match = session.submittingMessage?.id == queued.id
                if (match) session.submittingMessage = null
                match
            }
            // Phase 8.2 - the job died in the takeNext()-to-saveConversation() window
            // (e.g. Stop pressed during hydration/preprocess), so the user message was
            // never persisted anywhere. Put it back at the head instead of silently
            // dropping it. submittingMessage is cleared right after the save succeeds,
            // so a stop during a running generation does not requeue a persisted message.
            if (cause != null && neverPersisted && !queued.isEditing) {
                session.messageQueue.requeueFront(queued)
            }
            // Ended only once the message is back: a waiter that takes its message back (a cron
            // run) must find it there, or it would stay queued and run later on its own.
            queued.ticket?.drop()
        }
        beginMainGeneration(conversationId)
        session.setJob(job)
        return job
    }

    /**
     * Phase 16 — fast-path router entry. Returns `true` if the router successfully handled
     * the turn (synthesised an assistant message and stored it) so the caller knows to skip
     * the normal LLM dispatch. Returns `false` to fall through.
     */
    private suspend fun tryFastPathRoute(
        conversationId: Uuid,
        userParts: List<UIMessagePart>,
        afterUserSave: me.rerere.rikkahub.data.model.Conversation,
        assistant: Assistant,
    ): Boolean {
        // Headless paths (cron / sub-agent / external-automation / workflow) must always go
        // through the LLM — the fast-path is a per-user-turn optimisation, not a system-flow.
        if (me.rerere.rikkahub.data.ai.tools.HeadlessConversations.isHeadless(conversationId)) return false
        // Someone other than the owner (a room bridged to another person's chat is not headless): the
        // router reads his phone (battery, storage, Wi-Fi, his jobs), so the model answers instead.
        if (me.rerere.rikkahub.data.ai.mcp.control.isOthersTurn(conversationId)) return false

        // assistant is resolved from the conversation's own assistantId by the caller — do NOT
        // re-read the global getCurrentAssistant() here or a mid-turn assistant switch makes the
        // router read fastPathRouterEnabled / localTools off the wrong assistant.
        if (!assistant.fastPathRouterEnabled) return false

        val userText = userParts.filterIsInstance<UIMessagePart.Text>().joinToString(" ") { it.text }.trim()
        if (userText.isBlank()) return false

        val match = me.rerere.rikkahub.skills.FastPathRouter.route(userText) ?: return false

        // Tool list construction is non-trivial on assistants with many enabled categories
        // (allocates a fresh List<Tool> each call). Defer until AFTER a router match so the
        // common no-match path stays at a single regex scan + an early return.
        // Fast-path is gated on !isHeadless above; pass the caller context so any tools the
        // router fires inherit the right assistant id (workflows / sub-agents / etc).
        val tools = localTools.getTools(
            assistant.localTools,
            me.rerere.rikkahub.data.ai.tools.ToolInvocationContext(
                callerAssistantId = assistant.id.toString(),
                callerConversationId = conversationId.toString(),
                isHeadless = false,  // gated above
            ),
        )
        val tool = tools.firstOrNull { it.name == match.toolName } ?: run {
            android.util.Log.d("FastPathRouter", "matched intent=${match.intent} but tool=${match.toolName} not registered for assistant; falling through")
            return false
        }

        // The router is an LLM-skip optimisation, not an approval
        // bypass. If an intent ever routes to a tool that now requires a live approval
        // channel, fall through to the normal tool-call path where the prompt renders.
        if (me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults.requiresApproval(match.toolName)) {
            android.util.Log.w(
                "FastPathRouter",
                "intent=${match.intent} routes to approval-gated tool=${match.toolName}; falling through to LLM",
            )
            return false
        }

        // Defence-in-depth — even though v1's intent set is read-only, run HARDLINE here so
        // that adding a side-effecting intent later (e.g. "set brightness 50%") can't bypass
        // the floor by routing around the LLM-tool-call path that normally enforces it.
        val hardlineReason = me.rerere.rikkahub.data.ai.tools.HardlineCommandGuard
            .checkTool(match.toolName, match.args.toString())
        if (hardlineReason != null) {
            android.util.Log.w("FastPathRouter", "hardline-blocked intent=${match.intent} tool=${match.toolName}: $hardlineReason; falling through to LLM")
            return false
        }

        val rendered: String = try {
            val out = tool.execute(match.args)
            val rawText = out.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
            val parsed = runCatching {
                kotlinx.serialization.json.Json.parseToJsonElement(rawText).jsonObject
            }.getOrNull()
            val formatted = if (match.format != null && parsed != null) {
                runCatching { match.format.invoke(parsed) }
                    .onFailure { Log.w("FastPathRouter", "formatter for intent=${match.intent} threw; falling back to raw text", it) }
                    .getOrNull()
            } else null
            // Fall back to raw text if formatter throws or produces nothing.
            formatted?.takeIf { it.isNotBlank() } ?: rawText
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            android.util.Log.w("FastPathRouter", "tool ${match.toolName} threw, falling back to LLM", t)
            me.rerere.rikkahub.skills.FastPathRouterLog.record(
                me.rerere.rikkahub.skills.FastPathRouterLog.Entry(
                    whenMs = System.currentTimeMillis(),
                    intent = match.intent,
                    toolName = match.toolName,
                    userText = userText.take(120),
                    resultPreview = "tool threw: ${t.message?.take(80)}",
                    skippedLlm = false,
                )
            )
            return false
        }

        // Inject synthetic assistant message into the conversation.
        val withAssistant = afterUserSave.copy(
            messageNodes = afterUserSave.messageNodes + UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(UIMessagePart.Text(rendered)),
            ).toMessageNode(),
        )
        saveConversation(conversationId, withAssistant)
        me.rerere.rikkahub.skills.FastPathRouterLog.record(
            me.rerere.rikkahub.skills.FastPathRouterLog.Entry(
                whenMs = System.currentTimeMillis(),
                intent = match.intent,
                toolName = match.toolName,
                userText = userText.take(120),
                resultPreview = rendered.take(200),
                skippedLlm = true,
            )
        )
        return true
    }

    internal fun preprocessUserInputParts(
        parts: List<UIMessagePart>,
        assistant: Assistant,
    ): List<UIMessagePart> {
        return parts.map { part ->
            when (part) {
                is UIMessagePart.Text -> {
                    part.copy(
                        text = part.text.replaceRegexes(
                            assistant = assistant,
                            scope = AssistantAffectScope.USER,
                            visual = false
                        )
                    )
                }

                else -> part
            }
        }
    }

    // ---- 重新生成消息 ----

    fun regenerateAtMessage(
        conversationId: Uuid,
        message: UIMessage,
        regenerateAssistantMsg: Boolean = true,
        // SOTA round C - one-shot model override for this regenerate only; the
        // conversation keeps its configured model for everything else.
        modelOverrideId: Uuid? = null,
        /** Rooms: answer as this member instead (a new version of the reply). */
        requestedSpeaker: Uuid? = null,
    ) = synchronized(getOrCreateSession(conversationId)) {
        // A whisper's answer is never re-asked as someone else (they would see the whisper).
        val speakerOverride = requestedSpeaker?.takeIf {
            val state = getConversationFlow(conversationId).value
            me.rerere.rikkahub.room.RoomProjection.whisperFor(message, state.roomHostId ?: state.assistantId) == null
        }
        val session = getOrCreateSession(conversationId)
        val previousJob = session.getJob()

        val releaseForegroundWork = foregroundWorkTracker.acquire()
        val job = appScope.launch {
            try {
                awaitForegroundWorkReady()
                previousJob?.join()
                val conversation = session.state.value
                val replyBefore = conversation.lastReplyMark()
                // His Regenerate: what it sets off (an approval, a helper) is his too.
                session.turnStartedInApp = true

                // Locate the message's node up front. indexOf returns -1 when the node is no
                // longer in the conversation (e.g. it was edited or removed between the tap and
                // here). Both branches index off this: the USER branch would subList(0, 0) and
                // silently wipe the conversation, and the regenerate branch builds `0..<-1`,
                // whose endInclusive is -2, which handleMessageComplete turns into
                // subList(0, -1) and crashes ("fromIndex(0) > toIndex(-1)"). Bail on not-found.
                val node = conversation.getMessageNodeByMessage(message)
                val indexAt = conversation.messageNodes.indexOf(node)
                if (indexAt < 0) {
                    Log.w(TAG, "regenerateAtMessage: node for message ${message.id} not in conversation; skipping")
                    return@launch
                }
                if (message.role == MessageRole.USER) {
                    clearCompactionIfPrefixChanged(
                        conversationId,
                        before = conversation.messageNodes,
                        after = conversation.messageNodes.take(indexAt + 1),
                        reason = "regenerate from user message",
                    )
                    // A room re-runs the whole round, as a send does: it used to re-answer with the
                    // first member who had spoken only. The owner's message gets a new version;
                    // the earlier round stays with the old one.
                    if (conversation.roomMode.isRoom) {
                        saveConversation(conversationId, conversation.addVariant(indexAt, message.copy(id = Uuid.random())))
                        if (!roomRound.runIfRoom(conversationId, session.state.value)) {
                            handleMessageComplete(conversationId, TurnAttempt(modelOverrideId = modelOverrideId))
                        }
                        return@launch
                    }
                    // B7: "Crew task: …" asked again in a 1:1 with a lead runs as a crew task, as a send
                    // does. As in a room, his message gets a new version; the earlier task stays with the old one.
                    if (roomRound.startsOneToOneCrewTask(conversationId, conversation, message)) {
                        saveConversation(conversationId, conversation.addVariant(indexAt, message.copy(id = Uuid.random())))
                        if (!roomRound.runIfRoom(conversationId, session.state.value)) {
                            handleMessageComplete(conversationId, TurnAttempt(modelOverrideId = modelOverrideId))
                        }
                        return@launch
                    }
                    // What followed is kept as an earlier version (prepareUserRegenerate).
                    val prepared = me.rerere.rikkahub.service.chat.prepareUserRegenerate(conversation, indexAt, message)
                    saveConversation(conversationId, prepared.conversation)
                    // audit/rooms P2 - re-answering after a user message answers as whoever was
                    // speaking in what followed, so a room round does not silently continue
                    // in the host's voice. Null (nothing followed) keeps the 1:1 behaviour.
                    val cutSpeaker = conversation.messageNodes
                        .drop(indexAt + 1)
                        .firstNotNullOfOrNull { nodeState ->
                            nodeState.messages.lastOrNull { it.role == MessageRole.ASSISTANT }?.speakerId
                        }
                    handleMessageComplete(
                        conversationId,
                        TurnAttempt(
                            messageRange = prepared.messageRange,
                            modelOverrideId = modelOverrideId,
                            speakerAssistantId = cutSpeaker,
                            roomWake = prepared.messageRange?.let { regenerateWake(conversation, indexAt + 1, cutSpeaker) },
                        ),
                    )
                } else {
                    if (regenerateAssistantMsg) {
                        clearCompactionIfPrefixChanged(
                            conversationId,
                            before = conversation.messageNodes,
                            after = conversation.messageNodes.take(indexAt),
                            reason = "regenerate assistant message",
                        )
                        // The new answer becomes another version; the old one keeps what followed it.
                        // Not in a room: what follows a member's answer is the rest of the SAME
                        // round, which a branch put away as the old version's continuation, so the
                        // round shrank to the one new reply.
                        val room = conversation.roomMode.isRoom
                        saveConversation(conversationId, if (room) conversation else conversation.markBranched(indexAt))
                        // With the cue it was woken under. A regenerate without it re-runs the
                        // member under different instructions, so the answer is a different
                        // question's answer. Asked as another member, it answers as if asked by name.
                        val wake = if (speakerOverride != null) {
                            me.rerere.rikkahub.room.RoomWake(speakerOverride, isLast = false, reason = me.rerere.rikkahub.room.WakeReason.MENTIONED)
                        } else {
                            regenerateWake(conversation, indexAt, message.speakerId)
                        }
                        handleMessageComplete(
                            conversationId,
                            TurnAttempt(
                                messageRange = 0..<indexAt,
                                modelOverrideId = modelOverrideId,
                                // Regenerating a member's turn re-runs it as that member, not as
                                // the conversation's host.
                                speakerAssistantId = speakerOverride ?: message.speakerId,
                                roomWake = wake,
                            ),
                        )
                        // A room's regenerate and "ask as" spend like a round turn does, and one
                        // that called room_pass shows as a pass (or its emoji), never a tool card.
                        if (room) {
                            val nodeId = node?.id
                            getConversationFlow(conversationId).value.messageNodes.firstOrNull { it.id == nodeId }?.currentMessage
                                ?.takeIf { it.id != message.id }
                                ?.let { fresh ->
                                    roomParallel.recordSpend(
                                        conversationId,
                                        listOf(fresh),
                                        me.rerere.rikkahub.data.datastore.loadedSettings(settingsStore.settingsFlow),
                                    )
                                    roomParallel.settleRegenerated(conversationId, fresh, wake)
                                }
                        }
                    } else {
                        saveConversation(conversationId, conversation)
                    }
                }

                _generationDoneFlow.emit(TurnDone(conversationId, replyBefore, startedInApp = true))
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                session.messageQueue.pause()
                addError(e, conversationId, title = context.getString(R.string.error_title_regenerate_message), origin = ChatErrorOrigin.REPLY)
            } finally {
                releaseForegroundWork()
            }
        }

        job.invokeOnCompletion { releaseForegroundWork() }
        beginMainGeneration(conversationId)
        session.setJob(job)
    }

    // ---- Long-task mode (see LongTask.kt) ----

    private val _longTasks = MutableStateFlow<Map<Uuid, me.rerere.rikkahub.service.chat.LongTaskBudget>>(emptyMap())

    /** The chats in long-task mode and their budgets. */
    val longTasks: StateFlow<Map<Uuid, me.rerere.rikkahub.service.chat.LongTaskBudget>> = _longTasks.asStateFlow()

    /** Puts [conversationId] in long-task mode: [minutes] of work, at most [capUsd] spent (null = no cap). */
    fun startLongTask(conversationId: Uuid, minutes: Int, capUsd: Double?) {
        appScope.launch {
            val now = android.os.SystemClock.elapsedRealtime()
            val budget = me.rerere.rikkahub.service.chat.LongTaskBudget(
                startedElapsedMs = now,
                deadlineElapsedMs = now + minutes * 60_000L,
                capUsd = capUsd,
                costAtStartUsd = chatCostUsd(conversationId) ?: 0.0,
            )
            _longTasks.update { it + (conversationId to budget) }
        }
    }

    fun endLongTask(conversationId: Uuid) {
        _longTasks.update { it - conversationId }
        // The task's "Allow for this task" shell grants end with it.
        me.rerere.rikkahub.data.ai.tools.ToolApprovalAllowList.endTurn(conversationId)
    }

    /** A long-task round that threw: the task ends, and its shell grant with it. */
    internal fun endLongTaskOnFailure(conversationId: Uuid) {
        if (conversationId in _longTasks.value) endLongTask(conversationId)
    }

    /** The chat's budget while it still has time for another stretch; an expired one is dropped. */
    private fun activeLongTask(conversationId: Uuid): me.rerere.rikkahub.service.chat.LongTaskBudget? {
        val budget = _longTasks.value[conversationId] ?: return null
        val left = budget.remainingMs(android.os.SystemClock.elapsedRealtime())
        if (left < me.rerere.rikkahub.service.chat.LONG_TASK_MIN_STRETCH_MS) {
            endLongTask(conversationId)
            return null
        }
        return budget
    }

    /** A turn's deadline in long-task mode (never past the task's); null = the usual one. */
    internal fun longTaskDeadline(conversationId: Uuid): Long? = activeLongTask(conversationId)?.let {
        me.rerere.rikkahub.service.chat.longTaskTurnDeadline(
            me.rerere.rikkahub.data.ai.turnDeadlineFrom(android.os.SystemClock.elapsedRealtime()),
            it,
        )
    }

    /**
     * What the task has spent since it began; null when it can't be measured: nothing in the
     * chat can be priced, or the reply's own model has no price (the total would never grow).
     */
    private suspend fun longTaskSpentUsd(conversationId: Uuid, budget: me.rerere.rikkahub.service.chat.LongTaskBudget, reply: UIMessage): Double? {
        val settings = me.rerere.rikkahub.data.datastore.loadedSettings(settingsStore.settingsFlow)
        val price = { id: Uuid? -> settings.findModelById(id) }
        if (reply.usage != null && me.rerere.rikkahub.data.ai.cost.conversationCost(listOf(reply), price) == null) return null
        val messages = getConversationFlow(conversationId).value.messageNodes.flatMap { it.messages }
        return me.rerere.rikkahub.data.ai.cost.conversationCost(messages, price)?.let { it.usd - budget.costAtStartUsd }
    }

    private suspend fun chatCostUsd(conversationId: Uuid): Double? {
        val settings = me.rerere.rikkahub.data.datastore.loadedSettings(settingsStore.settingsFlow)
        val messages = getConversationFlow(conversationId).value.messageNodes.flatMap { it.messages }
        return me.rerere.rikkahub.data.ai.cost.conversationCost(messages) { id -> settings.findModelById(id) }?.usd
    }

    /**
     * Long-task mode: after a turn that the step or time limit cut off, picks the task up again
     * (from its own wrap-up) until it ends on its own, gets stuck, or the budget runs out. Runs in
     * the turn's job, so Stop ends it. Steps aside for a message the owner queued: the mode stays
     * on, so the turn that answers it is continued in turn. A message kept from before the app
     * closed does not count: it waits for his Resume and never runs on its own.
     */
    internal suspend fun continueLongTask(conversationId: Uuid) {
        while (true) {
            val budget = _longTasks.value[conversationId] ?: return
            if (getOrCreateSession(conversationId).messageQueue.state.value.messages.any { !it.restored }) return
            val reply = getConversationFlow(conversationId).value.currentMessages.lastOrNull() ?: return
            if (reply.role != MessageRole.ASSISTANT) return
            val mode = continueModeFor(reply.stopReason, reply)
            val step = me.rerere.rikkahub.service.chat.longTaskNext(
                budget = budget,
                nowElapsedMs = android.os.SystemClock.elapsedRealtime(),
                spentUsd = longTaskSpentUsd(conversationId, budget, reply),
                stopReason = reply.stopReason,
                mode = mode,
                // The app's own check already judged the task stuck (setup missing, say).
                gaveUp = reply.annotations.any { it is me.rerere.ai.ui.UIMessageAnnotation.Reflection && it.gaveUp },
            )
            val ended = when (step) {
                me.rerere.rikkahub.service.chat.LongTaskStep.CONTINUE -> null
                me.rerere.rikkahub.service.chat.LongTaskStep.IDLE -> {
                    // The task stopped on its own (done, stuck or failed): its shell grants end,
                    // unless a call still waits for his answer.
                    val waits = reply.parts.any { it is UIMessagePart.Tool && it.isPending }
                    if (me.rerere.rikkahub.service.chat.shellGrantsEndWithTurn(waits, inLongTask = false)) {
                        me.rerere.rikkahub.data.ai.tools.ToolApprovalAllowList.endTurn(conversationId)
                    }
                    return
                }
                me.rerere.rikkahub.service.chat.LongTaskStep.OUT_OF_TIME -> context.getString(R.string.long_task_out_of_time)
                me.rerere.rikkahub.service.chat.LongTaskStep.OUT_OF_MONEY ->
                    context.getString(R.string.long_task_out_of_money, formatUsd(budget.capUsd ?: 0.0))
                me.rerere.rikkahub.service.chat.LongTaskStep.UNPRICED -> context.getString(R.string.long_task_unpriced)
                me.rerere.rikkahub.service.chat.LongTaskStep.TOO_MANY ->
                    context.getString(R.string.long_task_too_many, budget.continues.toString())
            }
            if (ended != null) {
                endLongTask(conversationId)
                addError(
                    IllegalStateException(ended),
                    conversationId,
                    title = context.getString(R.string.long_task_ended_title),
                    origin = ChatErrorOrigin.WARNING,
                )
                return
            }
            val prepared = prepareContinuation(getConversationFlow(conversationId).value, reply.id) ?: return
            _longTasks.update { tasks ->
                tasks[conversationId]?.let { tasks + (conversationId to it.copy(continues = it.continues + 1)) } ?: tasks
            }
            saveConversation(conversationId, prepared.conversation)
            var finished = false
            try {
                handleMessageComplete(
                    conversationId,
                    TurnAttempt(
                        continueReplyId = reply.id,
                        continueMode = mode ?: ContinueMode.TASK,
                        turnDeadlineMs = longTaskDeadline(conversationId),
                        // No reflection pass on a round: the forced stop then writes its wrap-up,
                        // which the next round starts from.
                        reflectionDepth = 1,
                    ),
                )
                finished = true
            } finally {
                turns.restoreContinuedUsage(conversationId, reply.id, prepared, finished)
            }
        }
    }

    private fun formatUsd(usd: Double): String = "$" + java.math.BigDecimal(usd).setScale(2, java.math.RoundingMode.HALF_UP).toPlainString()

    /** E1 - notes sent while a turn runs, waiting for its next step. */
    internal val steerQueues = java.util.concurrent.ConcurrentHashMap<Uuid, MutableList<SteerNote>>()

    /** One mid-task note and where it came from (the web companion's keep the turn the browser's). */
    internal data class SteerNote(val text: String, val fromWeb: Boolean)

    /**
     * E1 - the owner redirects a running task. A step waiting for approval is answered "no" with
     * the note as the reason (what to do instead); a running turn reads the note at its next step.
     * False: nothing is running, so the caller sends it as an ordinary message. [ownerTyped]: he
     * typed it in the app, which gives YOLO back to the chat's turns; a note from the web companion
     * passes false and keeps the chat's web mark.
     */
    fun steer(conversationId: Uuid, text: String, ownerTyped: Boolean = true): Boolean {
        val note = text.trim().take(MAX_STEER_CHARS)
        if (note.isEmpty()) return false
        val conversation = getConversationFlow(conversationId).value
        if (conversation.roomMode.isRoom) return false
        val pending = conversation.currentMessages.lastOrNull()?.getTools()
            ?.firstOrNull { it.approvalState is me.rerere.ai.ui.ToolApprovalState.Pending }
        if (pending != null) {
            // A note he typed in the app: YOLO reaches this chat's turns again (WebCompanionTurns).
            if (ownerTyped) WebCompanionTurns.clear(conversationId)
            handleToolApproval(conversationId, pending.toolCallId, approved = false, reason = "The owner redirected: $note")
            return true
        }
        if (conversationId !in generatingConversationIds()) return false
        if (ownerTyped) WebCompanionTurns.clear(conversationId)
        steerQueues.compute(conversationId) { _, queued -> (queued ?: mutableListOf()).apply { add(SteerNote(note, fromWeb = !ownerTyped)) } }
        persistQueuedInput(conversationId)
        return true
    }

    /** E5 - replies already continued once after a dropped stream (bounded; a reply gets one try). */
    internal val autoContinuedReplies: MutableSet<Uuid> = java.util.Collections.synchronizedSet(
        java.util.Collections.newSetFromMap(object : java.util.LinkedHashMap<Uuid, Boolean>() {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Uuid, Boolean>?) = size > 64
        }),
    )

    /** Continue: writes the rest of a stopped reply into the same message. */
    fun continueAtMessage(conversationId: Uuid, message: UIMessage) = synchronized(getOrCreateSession(conversationId)) {
        val session = getOrCreateSession(conversationId)
        val previousJob = session.getJob()
        val releaseForegroundWork = foregroundWorkTracker.acquire()
        val job = appScope.launch {
            try {
                awaitForegroundWorkReady()
                previousJob?.join()
                val mode = continueModeFor(message.stopReason, message) ?: return@launch
                val prepared = prepareContinuation(session.state.value, message.id) ?: return@launch
                saveConversation(conversationId, prepared.conversation)
                val replyBefore = prepared.conversation.lastReplyMark()
                // His Continue: what it sets off (an approval, a helper) is his too.
                session.turnStartedInApp = true
                var finished = false
                try {
                    handleMessageComplete(
                        conversationId,
                        TurnAttempt(
                            continueReplyId = message.id,
                            continueMode = mode,
                            turnDeadlineMs = longTaskDeadline(conversationId),
                            // Rooms: the member who wrote the reply finishes it (no new cue, so it
                            // writes into its own message), not the conversation's own assistant.
                            speakerAssistantId = message.speakerId?.takeIf { prepared.conversation.roomMode.isRoom },
                        ),
                    )
                    finished = true
                } finally {
                    turns.restoreContinuedUsage(conversationId, message.id, prepared, finished)
                }
                continueLongTask(conversationId)
                _generationDoneFlow.emit(TurnDone(conversationId, replyBefore, startedInApp = true))
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                endLongTaskOnFailure(conversationId)
                session.messageQueue.pause()
                addError(e, conversationId, title = context.getString(R.string.error_title_generation), origin = ChatErrorOrigin.REPLY)
            } finally {
                releaseForegroundWork()
            }
        }
        job.invokeOnCompletion { releaseForegroundWork() }
        beginMainGeneration(conversationId)
        session.setJob(job)
    }

    // ---- 工具审批 / 重跑 / 修复 (I8.4: moved to ChatApprovalController; public entry points delegate) ----

    internal val approval: ChatApprovalController by lazy { ChatApprovalController(approvalHost()) }

    /** The tools a turn gets (ChatToolAssembly, Phase S.5). */
    internal val toolAssembly: me.rerere.rikkahub.service.chat.ChatToolAssembly by lazy {
        me.rerere.rikkahub.service.chat.ChatToolAssembly(toolAssemblyHost())
    }

    /** The room half of the engine (Phase S.2, ChatRoomOrchestrator); these names pass through to it. */
    internal val rooms: me.rerere.rikkahub.service.chat.ChatRoomOrchestrator by lazy {
        me.rerere.rikkahub.service.chat.ChatRoomOrchestrator(this)
    }

    /** What the room controllers see of the engine (Phase S.3, RoomHost). */
    internal val roomHost: me.rerere.rikkahub.service.chat.RoomHost by lazy {
        object : me.rerere.rikkahub.service.chat.RoomHost {
            override val settingsStore get() = this@ChatService.settingsStore
            override val providerManager get() = this@ChatService.providerManager
            override val errors get() = this@ChatService.errors
            override fun getConversationFlow(conversationId: Uuid) = this@ChatService.getConversationFlow(conversationId)
            override fun updateConversationState(conversationId: Uuid, update: (Conversation) -> Conversation) =
                this@ChatService.updateConversationState(conversationId, update)
            override suspend fun persistLiveState(conversationId: Uuid) = this@ChatService.persistLiveState(conversationId)
            override fun addError(error: Throwable, conversationId: Uuid?) = this@ChatService.addError(error, conversationId)
            override suspend fun handleMessageComplete(
                conversationId: Uuid,
                speakerAssistantId: Uuid,
                turnDeadlineMs: Long?,
                roomWake: RoomWake?,
                roomTurn: me.rerere.rikkahub.room.RoomMemberTurn?,
            ) {
                this@ChatService.handleMessageComplete(
                    conversationId = conversationId,
                    attempt = TurnAttempt(
                        speakerAssistantId = speakerAssistantId,
                        turnDeadlineMs = turnDeadlineMs,
                        roomWake = roomWake,
                        roomTurn = roomTurn,
                    ),
                )
            }
            // A message kept from before the app closed waits for his Resume: it pauses nothing.
            // Nor does a worker's result: it is not his word.
            override fun ownerMessageQueued(conversationId: Uuid): Boolean =
                sessions[conversationId]?.messageQueue?.state?.value?.messages?.any { m ->
                    m.appOrigin == null && !m.restored && m.parts.none { it is UIMessagePart.SubAgentResult }
                } == true
            override suspend fun roomOwnerName(): String = rooms.ownerName(this@ChatService.settingsStore.settingsFlow.value)
        }
    }
    private val roomRound get() = rooms.roomRound
    internal val roomParallel get() = rooms.roomParallel
    internal fun roomIsCalm(conversationId: Uuid): Boolean = rooms.roomIsCalm(conversationId)
    fun nudgeRoomMember(conversationId: Uuid, member: Uuid, text: String): Boolean = rooms.nudgeRoomMember(conversationId, member, text)
    suspend fun endTeamTask(conversationId: Uuid) = rooms.endTeamTask(conversationId)
    fun answerRoomChatOrTask(conversationId: Uuid, partOfTask: Boolean): Boolean = rooms.answerRoomChatOrTask(conversationId, partOfTask)
    fun roomPresenceFlow(conversationId: Uuid): StateFlow<me.rerere.rikkahub.room.RoomPresence> = rooms.roomPresenceFlow(conversationId)
    internal fun updateRoomPresence(
        conversationId: Uuid,
        update: (me.rerere.rikkahub.room.RoomPresence) -> me.rerere.rikkahub.room.RoomPresence,
    ) = rooms.updateRoomPresence(conversationId, update)
    private val roomRepairing get() = rooms.roomRepairing
    fun continueRoomHops(conversationId: Uuid): Boolean = rooms.continueRoomHops(conversationId)
    fun dismissRoomHops(conversationId: Uuid) = rooms.dismissRoomHops(conversationId)
    fun allowRoomOnce(conversationId: Uuid) = rooms.allowRoomOnce(conversationId)

    /** Rooms (C2): what changed the mind marked on [messageId]; kept once found, null when it can't be told. */
    suspend fun explainRoomMindChange(conversationId: Uuid, messageId: Uuid): me.rerere.rikkahub.room.RoomMindChange.Explanation? =
        rooms.roomMindChange.explain(conversationId, messageId)

    /**
     * Every new main generation (send, regenerate, continue, a room round, an approval resuming
     * the turn) starts here: the previous turn's background work (title, extraction, room minutes,
     * the summary distill) is cancelled. Each of those reads the conversation, works for a while
     * and saves; left running across a new turn it raced it, a room's minutes could save over a
     * round in progress, and only send, regenerate and continue used to cancel them.
     */
    /**
     * Writes the conversation's live state to the database, without replacing it. Room work that
     * changed one field (minutes, a split card, the team task, the round's end) then saved
     * "the live value" as a whole snapshot: by the time the save swapped it in, a member still
     * streaming had written more, and the snapshot put the older text back. Pair a field change
     * through [updateConversationState] with this.
     */
    suspend fun persistLiveState(conversationId: Uuid) {
        streamingPersistence.mark(conversationId)
        streamingPersistence.persistNow(conversationId, updateSearchIndex = true)
    }

    /**
     * Rooms: "Sum up" - the host writes a short synthesis of where the room stands
     * (ChatRoomOrchestrator.sumUp). Runs on the service's scope, so leaving the screen does not
     * cut it.
     */
    fun sumUpRoom(conversationId: Uuid) {
        appScope.launch {
            try {
                rooms.sumUp(conversationId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failed: Exception) {
                Log.w(TAG, "room sum-up failed", failed)
                addError(failed, conversationId)
            }
        }
    }

    /**
     * Rooms (C3): the aside [asideId] is closed. Once its members said something, its one line
     * goes to the room it came from (ChatRoomAside), on the service's scope, so leaving the screen
     * does not cut it.
     */
    fun closeRoomAside(asideId: Uuid) {
        appScope.launch {
            try {
                rooms.roomAside.close(asideId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failed: Exception) {
                Log.w(TAG, "room aside close failed", failed)
            }
        }
    }

    /** Rooms: the query embedding a round's members wait on, by "conversation, query". */
    private val roomQueryEmbeddings = java.util.concurrent.ConcurrentHashMap<String, CompletableDeferred<Unit>>()

    /**
     * Rooms: every member of a round recalls for the same owner message at the same moment, and
     * each used to make its own embedding call for it. The first member makes the call; the rest
     * wait for it and then find the vector in the gateway's query cache. The wait is bounded by
     * recall's own embedding budget: past it each member's recall goes on as before.
     */
    internal suspend fun shareRoomQueryEmbedding(conversationId: Uuid, query: String) {
        val gateway = org.koin.core.context.GlobalContext.getOrNull()
            ?.getOrNull<me.rerere.rikkahub.data.ai.memory.EmbeddingGateway>() ?: return
        val key = "$conversationId\u0000$query"
        val mine = CompletableDeferred<Unit>()
        val running = roomQueryEmbeddings.putIfAbsent(key, mine)
        if (running == null) {
            appScope.launch(Dispatchers.IO) {
                try {
                    gateway.embedText(query)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failed: Exception) {
                    Log.w(TAG, "room query embedding failed; each member embeds on its own", failed)
                } finally {
                    mine.complete(Unit)
                    // Later members find the vector in the gateway's cache.
                    roomQueryEmbeddings.remove(key, mine)
                }
            }
        }
        withTimeoutOrNull(MemoryRepository.RECALL_EMBED_BUDGET_MS) { (running ?: mine).await() }
    }

    /**
     * Rooms: of a member's own recalled memories, the ones it alone brings: matched to the
     * message (not pinned, not a stand-in shown because nothing matched).
     */
    internal fun roomPrivateHitsOf(
        own: List<me.rerere.rikkahub.data.model.AssistantMemory>,
        conversationKey: String,
    ): List<me.rerere.rikkahub.data.model.AssistantMemory> =
        me.rerere.rikkahub.room.RoomPrivateRecall.hits(own) { id ->
            me.rerere.rikkahub.data.ai.memory.RecallSignalCache.shared.signalFor(conversationKey, id)?.detail ==
                me.rerere.rikkahub.data.ai.memory.STAND_IN_DETAIL
        }

    /**
     * D5: one fast-model call keeps the recalled memories that would help with [message]. Pinned
     * memories always stay; fewer than [MemoryRelevance.MIN_CANDIDATES] others, only stand-ins, no
     * fast model, a timeout or an unreadable answer: everything recall found stays.
     */
    internal suspend fun checkMemoryRelevance(
        conversationId: Uuid,
        message: String,
        recalled: List<me.rerere.rikkahub.data.model.AssistantMemory>,
        settings: Settings,
    ): List<me.rerere.rikkahub.data.model.AssistantMemory> {
        val candidates = recalled.filterNot { it.pinned }
        if (candidates.size < me.rerere.rikkahub.data.ai.memory.MemoryRelevance.MIN_CANDIDATES) return recalled
        // E4 - every candidate is already a strong match for this message: nothing to filter,
        // so the turn does not wait on a model call.
        val signals = me.rerere.rikkahub.data.ai.memory.RecallSignalCache.shared
        if (candidates.all { memory ->
                signals.signalFor(conversationId.toString(), memory.id)?.bucket == me.rerere.rikkahub.data.ai.memory.ScoreBucket.STRONG
            }
        ) {
            return recalled
        }
        val counts = me.rerere.rikkahub.data.ai.memory.MemoryRelevance.Counts
        // Recall had nothing to rank by and served its newest rows as stand-ins: none of them was
        // matched to the message, so a call to sort them out costs more than they do.
        if (candidates.all { memory ->
                signals.signalFor(conversationId.toString(), memory.id)?.detail == me.rerere.rikkahub.data.ai.memory.STAND_IN_DETAIL
            }
        ) {
            counts.skippedStandIns.incrementAndGet()
            return recalled
        }
        val startedMs = android.os.SystemClock.elapsedRealtime()
        val model = settings.findModelById(settings.fastModelId) ?: return recalled
        val provider = model.findProvider(settings.providers)?.takeIf { it.enabled } ?: return recalled
        val prompt = me.rerere.rikkahub.data.ai.memory.MemoryRelevance.prompt(message, candidates.map { it.id to it.content })
        var timedOut = false
        val ask: suspend () -> String? = {
            kotlinx.coroutines.withTimeoutOrNull(MEMORY_RELEVANCE_TIMEOUT_MS) {
                providerManager.getProviderByType(provider).generateBackgroundText(
                    source = "memory_relevance",
                    conversationId = conversationId.toString(),
                    providerSetting = provider,
                    messages = listOf(UIMessage.user(prompt)),
                    // No thinking: a thinking fast model spent the 200 tokens or the time on it.
                    params = backgroundTextGenerationParams(model).copy(maxTokens = 200),
                ).message.toText()
            }.also { if (it == null) timedOut = true }
        }
        val raw = try {
            ask()
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failed: Exception) {
            Log.w(TAG, "memory relevance check failed; recall kept as it was", failed)
            null
        }
        if (raw == null) {
            if (timedOut) {
                counts.timeouts.incrementAndGet()
                Log.w(TAG, "memory relevance check timed out after $MEMORY_RELEVANCE_TIMEOUT_MS ms; recall kept as it was (${counts.line()})")
            }
            return recalled
        }
        val keep = me.rerere.rikkahub.data.ai.memory.MemoryRelevance.parse(raw, candidates.mapTo(HashSet()) { it.id })
            ?: return recalled
        counts.kept.addAndGet(keep.size)
        counts.dropped.addAndGet(candidates.size - keep.size)
        Logging.log(
            TAG,
            "memory relevance: kept ${keep.size} of ${candidates.size} in ${android.os.SystemClock.elapsedRealtime() - startedMs} ms",
        )
        return recalled.filter { it.pinned || it.id in keep }
    }

    internal fun beginMainGeneration(conversationId: Uuid) {
        auxJobs.cancelForNewTurn(conversationId)
    }

    /** Tool-approval surface types - stay nested here for API stability (I8.4 moved only the bodies). */
    enum class ApprovalScope { Once, ChatScope, Always }
    sealed class RerunToolResult {
        data object Success : RerunToolResult()
        data class Failure(val message: String): RerunToolResult()
    }

    fun handleToolApproval(
        conversationId: Uuid,
        toolCallId: String,
        approved: Boolean,
        reason: String = "",
        answer: String? = null,
        scope: ApprovalScope = ApprovalScope.Once,
        toolName: String? = null,
    )
        = approval.handleToolApproval(conversationId, toolCallId, approved, reason, answer, scope, toolName)

    /** Whether [toolCallId] still waits for his answer (after a restart too); false: already handled. */
    suspend fun isToolApprovalPending(conversationId: Uuid, toolCallId: String): Boolean
        = approval.isPending(conversationId, toolCallId)

    /** A tap on a card: applied when the call still waits; false (nothing applied): already handled. */
    suspend fun answerToolApproval(
        conversationId: Uuid,
        toolCallId: String,
        approved: Boolean,
        reason: String = "",
        answer: String? = null,
        scope: ApprovalScope = ApprovalScope.Once,
        toolName: String? = null,
    ): Boolean
        = approval.answerIfPending(conversationId, toolCallId, approved, reason, answer, scope, toolName)

    suspend fun rerunTool(conversationId: Uuid, toolCallId: String) : RerunToolResult
        = approval.rerunTool(conversationId, toolCallId)

    suspend fun repairOrphanedPendingToolsOnBoot()
        = approval.repairOrphanedPendingToolsOnBoot()

    /** His "I trust this chat" (ChatApprovalController.trustOutsideText); true when the mark was saved. */
    suspend fun trustOutsideText(conversationId: Uuid): Boolean
        = approval.trustOutsideText(conversationId)

    // ---- 处理消息补全 ----

    /**
     * The wake a regenerated member turn should reuse: the reason its old answer recorded, else
     * derived from the planner's inputs (the room mode, the host and who spoke before). Null
     * outside a room, so a 1:1 regenerate is byte-identical to what it was.
     */
    private fun regenerateWake(
        conversation: Conversation,
        indexAt: Int,
        speaker: Uuid?,
    ): RoomWake? {
        if (speaker == null || !conversation.roomMode.isRoom) return null
        // A whisper stays one: the regenerated answer (or the answer to a regenerated whisper)
        // is private too.
        val host = conversation.roomHostId ?: conversation.assistantId
        val around = listOfNotNull(
            conversation.messageNodes.getOrNull(indexAt)?.currentMessage,
            conversation.messageNodes.take(indexAt).lastOrNull { me.rerere.rikkahub.room.RoomAside.opensRound(it.currentMessage) }?.currentMessage,
        )
        if (around.any { me.rerere.rikkahub.room.RoomProjection.whisperFor(it, host) != null }) {
            return RoomWake(speaker, isLast = false, reason = me.rerere.rikkahub.room.WakeReason.WHISPER)
        }
        val previousSpeaker = conversation.messageNodes
            .take(indexAt)
            .asReversed()
            .firstOrNull { node -> node.currentMessage.role == MessageRole.ASSISTANT }
            ?.currentMessage
            ?.speakerId
        // The old answer's own reason: a member he named or replied to stays one (and answers in full).
        val recorded = conversation.messageNodes.getOrNull(indexAt)?.currentMessage
            ?.takeIf { it.role == MessageRole.ASSISTANT && it.speakerId == speaker }
            ?.annotations?.filterIsInstance<me.rerere.ai.ui.UIMessageAnnotation.RoomTurn>()?.firstOrNull()?.reason
        return RoomWake.forRegenerate(
            speaker = speaker,
            host = conversation.roomHostId ?: conversation.assistantId,
            mode = conversation.roomMode,
            previousSpeaker = previousSpeaker,
            recorded = recorded,
        )
    }

    /** One chat turn, step by step (service/chat/turn, TurnRunner). */
    internal val turns: TurnRunner by lazy { TurnRunner(turnHost()) }

    internal suspend fun handleMessageComplete(
        conversationId: Uuid,
        // Everything this attempt runs with (see TurnAttempt); the retries derive from it (TurnRunner).
        attempt: TurnAttempt = TurnAttempt(),
    ) = turns.run(conversationId, attempt)

    /**
     * Token-budget alert: fires a notification when this conversation crosses its soft or
     * hard cap for the first time (once per crossing; re-arms after usage falls back under
     * the soft cap). Best-effort - a failure here must never disturb the turn.
     */
    internal fun maybeAnnounceBudgetAlert(
        conversationId: Uuid,
        assistant: me.rerere.rikkahub.data.model.Assistant,
        conversation: Conversation,
    ) {
        runCatching {
            val snapshot = TokenBudgetTracker.snapshot(
                conversation = conversation,
                softCap = assistant.tokenBudgetSoftCap,
                hardCap = assistant.tokenBudgetHardCap,
            )
            val key = conversationId.toString()
            val decision = BudgetAlertEvaluator.evaluate(
                current = snapshot.status,
                lastAnnounced = BudgetAlertStateStore.lastAnnounced(key),
                alertsEnabled = assistant.tokenBudgetAlertsEnabled,
            )
            when (decision) {
                BudgetAlertEvaluator.Decision.NONE -> Unit
                BudgetAlertEvaluator.Decision.RESET -> BudgetAlertStateStore.clear(key)
                BudgetAlertEvaluator.Decision.ANNOUNCE_WARN -> {
                    notifications.announceBudgetAlert(conversationId, snapshot, hard = false)
                    BudgetAlertStateStore.set(key, snapshot.status)
                }

                BudgetAlertEvaluator.Decision.ANNOUNCE_HARD -> {
                    notifications.announceBudgetAlert(conversationId, snapshot, hard = true)
                    BudgetAlertStateStore.set(key, snapshot.status)
                }
            }
        }.onFailure {
            Log.w(TAG, "maybeAnnounceBudgetAlert failed", it)
        }
    }

    /** Whether the workspace bound to the turn's assistant shows his Download folder; unreadable counts as on. */
    internal suspend fun workspaceDownloadOn(workspaceId: Uuid?): Boolean = try {
        workspaceId != null && workspaceRepository.downloadMountEnabled(workspaceId.toString())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "workspace Download mount unreadable; counted as on", e)
        true
    }

    // ---- 生成标题 / 建议 (I8.2: moved to ChatAuxJobController; public entry points delegate) ----

    internal val aux: ChatAuxJobController by lazy { ChatAuxJobController(auxHost()) }

    /**
     * Daily memory upkeep: profile refresh per assistant, a duplicate and a conflict scan per
     * scope, emptying "Recently deleted" of anything past 30 days, plus a weekly digest
     * notification that only fires when something needs attention. Nothing is merged or
     * deleted here: duplicates are only counted and offered in the weekly check-up (the
     * automatic merge once deleted the owner's own facts, e.g. "lives in Lisbon" swallowed by
     * "sister lives in Lisbon").
     */
    suspend fun runDailyMemoryUpkeep() {
        val settings = me.rerere.rikkahub.data.datastore.loadedSettings(settingsStore.settingsFlow)
        val assistants = settings.assistants.filter { it.enableMemory }
        if (assistants.isEmpty()) return
        val digestFile = java.io.File(context.filesDir, "db/memory_digest.txt")
        val lastDigestAt = runCatching { digestFile.readText().trim().toLong() }.getOrDefault(0L)
        val now = System.currentTimeMillis()
        // One build per memory pool: every assistant on shared memory maps to the same profile,
        // which was rewritten once per assistant in a row.
        for (assistant in assistants.distinctBy { if (it.useGlobalMemory) MemoryRepository.GLOBAL_MEMORY_ID else it.id.toString() }) {
            runCatching { aux.refreshUserProfile(assistant) }
                .onFailure { Log.w(TAG, "daily profile refresh failed for ${assistant.id}", it) }
        }
        val scopes = assistants.mapTo(LinkedHashSet()) { assistant ->
            if (assistant.useGlobalMemory) {
                MemoryRepository.GLOBAL_MEMORY_ID
            } else {
                assistant.id.toString()
            }
        }
        var reviewCount = 0
        var conflictCount = 0
        var newCount = 0
        runCatching { memoryRepository.pruneTrash(now) }
            .onFailure { Log.w(TAG, "emptying old memories from the bin failed", it) }
        // A memory gone from the bin takes its text with it: the revisions held it for good.
        try {
            memoryRepository.pruneRevisionOrphans()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "pruning revisions of deleted memories failed", e)
        }
        // Memory plan 1.4 - belief, evidence and idea rows of memories now gone for good.
        try {
            memoryRepository.pruneBeliefOrphans()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "pruning belief rows of deleted memories failed", e)
        }
        for (scope in scopes) {
            runCatching {
                // Likely duplicates count as things to review; the check-up offers Merge / Keep both.
                reviewCount += memoryRepository.suggestDuplicates(scope)?.size ?: 0
                conflictCount += memoryRepository.findSuspectedConflicts(scope)?.size ?: 0
                val rows = memoryRepository.getMemoriesOfAssistant(scope)
                reviewCount += me.rerere.rikkahub.data.ai.memory.reviewCandidatesOf(rows, now).size
                newCount += rows.count { row ->
                    (row.updatedAt ?: row.createdAt ?: 0L) > lastDigestAt
                }
            }.onFailure { Log.w(TAG, "memory upkeep failed for scope $scope", it) }
        }
        if (!me.rerere.rikkahub.data.ai.memory.memoryDigestWorthNotifying(reviewCount, conflictCount)) return
        if (!me.rerere.rikkahub.data.ai.memory.memoryDigestDue(lastDigestAt, now)) return
        postMemoryDigest(reviewCount, conflictCount, newCount)
        runCatching {
            digestFile.parentFile?.mkdirs()
            digestFile.writeText(now.toString())
        }.onFailure { Log.w(TAG, "memory digest marker write failed", it) }
    }

    /** The weekly "memory check-up" notification. */
    private fun postMemoryDigest(reviewCount: Int, conflictCount: Int, newCount: Int) {
        if (!me.rerere.rikkahub.utils.NotificationUtil.hasNotificationPermission(context)) return
        val nm = context.getSystemService(android.app.NotificationManager::class.java)
        if (nm.getNotificationChannel(MEMORY_DIGEST_CHANNEL) == null) {
            nm.createNotificationChannel(
                android.app.NotificationChannel(
                    MEMORY_DIGEST_CHANNEL,
                    "Memory check-up",
                    android.app.NotificationManager.IMPORTANCE_DEFAULT,
                ),
            )
        }
        val pending = android.app.PendingIntent.getActivity(
            context,
            0,
            android.content.Intent(context, me.rerere.rikkahub.RouteActivity::class.java).apply {
                flags = android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE,
        )
        me.rerere.rikkahub.utils.NotificationUtil.notify(
            context,
            MEMORY_DIGEST_CHANNEL,
            MEMORY_DIGEST_NOTIFICATION_ID,
        ) {
            title = context.getString(R.string.memory_digest_title)
            content = context.getString(R.string.memory_digest_body, reviewCount, conflictCount, newCount)
            category = androidx.core.app.NotificationCompat.CATEGORY_STATUS
            contentIntent = pending
            autoCancel = true
        }
    }

    /**
     * Flip the incognito marker. Rides the normal save path so the row
     * and every flow observer update atomically with the change.
     */
    suspend fun setConversationEphemeral(conversationId: Uuid, ephemeral: Boolean) {
        val current = getConversationFlow(conversationId).value
        if (current.isEphemeral == ephemeral) return
        mutations.saveConversation(conversationId, current.copy(isEphemeral = ephemeral))
    }

    /**
     * Conversations with a generation in flight; read by the state-aware
     * Stop QS tile (and shared with the streaming-persistence sweep).
     */
    fun generatingConversationIds(): Set<Uuid> =
        sessions.values.filter { it.isGenerating }.map { it.id }.toSet()

    /** True while the chat has memory work (extraction, distillation) running. Test-observability hook. */
    internal fun hasMemoryWork(conversationId: Uuid): Boolean = auxJobs.hasMemoryWork(conversationId)

    /** Manual refresh for ONE assistant (memory screen "Refresh now"). */
    suspend fun refreshUserProfile(assistantId: Uuid) {
        val settings = me.rerere.rikkahub.data.datastore.loadedSettings(settingsStore.settingsFlow)
        settings.getAssistantById(assistantId)?.let { assistant ->
            runCatching { aux.refreshUserProfile(assistant) }
                .onFailure { Log.w(TAG, "refreshUserProfile failed for $assistantId", it) }
        }
    }

    suspend fun generateTitle(
        conversationId: Uuid,
        conversation: Conversation,
        force: Boolean = false
    ) = aux.generateTitle(conversationId, conversation, force)

    // ---- 压缩对话历史 (I8.5: moved to ChatCompactionController; entry points delegate) ----

    internal val compactionController: ChatCompactionController by lazy { ChatCompactionController(compactionHost()) }


    internal suspend fun clearCompactionIfPrefixChanged(

        conversationId: Uuid,

        before: List<MessageNode>,

        after: List<MessageNode>,

        reason: String,

    )
        = compactionController.clearCompactionIfPrefixChanged(conversationId, before, after, reason)

    internal suspend fun compressConversation(

        conversationId: Uuid,

        conversation: Conversation,

        additionalPrompt: String,

        targetTokens: Int,

        keepRecentMessages: Int = 32

    ) : Result<Unit>
        = compactionController.compressConversation(conversationId, conversation, additionalPrompt, targetTokens, keepRecentMessages)

    fun compressConversationAsync(

        conversationId: Uuid,

        conversation: Conversation,

        additionalPrompt: String,

        targetTokens: Int,

        keepRecentMessages: Int = 32,

    ) : Deferred<Result<Unit>>
        = compactionController.compressConversationAsync(conversationId, conversation, additionalPrompt, targetTokens, keepRecentMessages)

    /**
     * SOTA round C - attach a Reflection annotation to the force-ended attempt so the chat
     * shows why there is a second pass (or why the agent stopped). [updateConversationState]
     * only mutates the in-memory session, so persist explicitly - a give-up reflection runs
     * at the very end of the turn with no later save to carry the annotation to disk.
     */
    internal suspend fun attachReflectionAnnotation(
        conversationId: Uuid,
        messageId: Uuid,
        gaveUp: Boolean,
        note: String,
    ) {
        updateConversationState(conversationId) { current ->
            current.updateRoomMessage(messageId) { msg ->
                if (msg.annotations.none { it is UIMessageAnnotation.Reflection }) {
                    msg.copy(annotations = msg.annotations + UIMessageAnnotation.Reflection(gaveUp, note))
                } else {
                    msg
                }
            }
        }
        saveLiveState(conversationId)
    }

    /**
     * The reflection on a turn the app force-ended ([stopReason]), read from [messages] (the
     * user's request, this turn's tools and their last errors). A setup problem gives up at once;
     * otherwise one fast-model call.
     */
    internal suspend fun reflectOnMessages(
        conversationId: Uuid,
        stopReason: String,
        messages: List<UIMessage>,
    ): ReflectionPolicy.Outcome {
        val userText = messages
            .lastOrNull(me.rerere.rikkahub.room.RoomAside::opensRound)?.toText().orEmpty()
        val toolSummary = messages
            .takeLastWhile { !me.rerere.rikkahub.room.RoomAside.opensRound(it) }
            .flatMap { it.getTools() }
            .map { it.toolName }
            .distinct()
            .take(20)
            .joinToString(", ")
        // The turn's last few tool errors: the reflection reasons about what actually
        // failed, and a setup problem (accessibility off, Termux missing) gives up at once.
        val recentErrors = messages
            .takeLastWhile { !me.rerere.rikkahub.room.RoomAside.opensRound(it) }
            .flatMap { it.getTools() }
            .mapNotNull { tool ->
                me.rerere.rikkahub.data.ai.toolErrorMessage(tool.output)?.let { "${tool.toolName}: $it" }
            }
            .takeLast(ReflectionPolicy.MAX_ERRORS)
        val setupBlocker = ReflectionPolicy.setupBlocker(recentErrors)
        val session = getOrCreateSession(conversationId)
        session.processingStatus.value = context.getString(R.string.chat_page_reflecting)
        val outcome = if (setupBlocker != null) {
            ReflectionPolicy.Outcome.GiveUp("Needs setup first: ${setupBlocker.take(ReflectionPolicy.MAX_REASON_CHARS)}")
        } else {
            reflectOnForcedEnd(
                userText = userText,
                lastAssistantText = messages.lastOrNull()?.toText().orEmpty(),
                toolSummary = toolSummary,
                stopReason = stopReason,
                recentErrors = recentErrors,
            )
        }
        session.processingStatus.value = null
        return outcome
    }

    /**
     * SOTA round C - one fast-model reflection call for a force-ended turn. Returns None on
     * any failure (unresolved/disabled provider, timeout, unparseable output); the turn
     * then keeps today's honest stop. Never swallows cancellation.
     */
    private suspend fun reflectOnForcedEnd(
        userText: String,
        lastAssistantText: String,
        toolSummary: String,
        stopReason: String,
        recentErrors: List<String>,
    ): ReflectionPolicy.Outcome = withContext(Dispatchers.IO) {
        withTimeoutOrNull(20_000) {
            try {
                val settings = me.rerere.rikkahub.data.datastore.loadedSettings(settingsStore.settingsFlow)
                // Never a model on the phone: its engine holds the chat, and the honest stop stands.
                val (model, provider) = me.rerere.rikkahub.data.ai.optionalHelperModel(settings, settings.getCurrentChatModel())
                    ?: return@withTimeoutOrNull ReflectionPolicy.Outcome.None
                val handler = providerManager.getProviderByType(provider)
                val result = handler.generateBackgroundText(
                    source = "reflection",
                    providerSetting = provider,
                    messages = listOf(
                        UIMessage.user(
                            ReflectionPolicy.buildPrompt(
                                userText = userText,
                                lastAssistantText = lastAssistantText,
                                toolSummary = toolSummary,
                                stopReason = stopReason,
                                recentErrors = recentErrors,
                            )
                        )
                    ),
                    params = backgroundTextGenerationParams(model, settings.fastModelReasoningLevel),
                )
                ReflectionPolicy.parse(result.message.toText())
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.w(TAG, "reflection pass failed; keeping the honest stop", e)
                ReflectionPolicy.Outcome.None
            }
        } ?: ReflectionPolicy.Outcome.None
    }

    internal suspend fun awaitForegroundWorkReady() {
        // Reassert the service for every model round. This is cheap when it is already running,
        // and recovers when an OEM reclaimed it between a tool result and the next request.
        foregroundGate.start(context)
        if (!foregroundGate.awaitReady()) {
            // Keep the operation usable on devices that reject FGS promotion, while making the
            // degraded path explicit in logs. Normal interactive sends wait only until the
            // service confirms startForeground() and wake-lock acquisition.
            Log.w(TAG, "Chat foreground service was not ready before work started")
        }
    }

    // ---- 通知 (I8.1: moved to ChatNotificationController; entry points delegate) ----

    internal val notifications: ChatNotificationController by lazy { ChatNotificationController(notificationHost()) }

    /** Public alias of the conversation deep link for notification producers. */
    fun conversationPendingIntent(conversationId: Uuid): PendingIntent =
        notifications.conversationPendingIntent(conversationId)

    // ---- 对话状态 / 消息操作 (I8.3: moved to ChatConversationMutationController; public entry points delegate) ----

    internal val mutations: ChatConversationMutationController by lazy { ChatConversationMutationController(mutationHost()) }

    /** Panel answer types - stay nested here so the public askPanel surface keeps its shape (I8.3). */
    data class PanelAnswer(val model: String, val text: String?, val error: String?)
    data class PanelTurn(val question: String, val answers: List<PanelAnswer>)

    /** Internal hub for sibling controllers (ChatAuxJobController) - I8.3 move. */
    internal suspend fun persistConversationSnapshot(
        conversationId: Uuid,
        conversation: Conversation,
        updateSearchIndex: Boolean = true,
    ): Boolean = mutations.persistConversationSnapshot(conversationId, conversation, updateSearchIndex)
    fun updateConversationState(conversationId: Uuid, update: (Conversation) -> Conversation)
        = mutations.updateConversationState(conversationId, update)

    suspend fun setConversationMemoryEnabled(conversationId: Uuid, enabled: Boolean?)
        = mutations.setConversationMemoryEnabled(conversationId, enabled)

    suspend fun setConversationPinned(conversationId: Uuid, pinned: Boolean)
        = mutations.setConversationPinned(conversationId, pinned)

    suspend fun moveConversationToFolder(conversationId: Uuid, folderId: Uuid?)
        = mutations.moveConversationToFolder(conversationId, folderId)

    suspend fun renameConversation(conversationId: Uuid, title: String)
        = mutations.renameConversation(conversationId, title)

    fun hasGeneratingConversationInFolder(folderId: Uuid): Boolean
        = mutations.hasGeneratingConversationInFolder(folderId)

    suspend fun deleteFolder(folderId: Uuid)
        = mutations.deleteFolder(folderId)

    suspend fun saveIfSessionTracked(conversationId: Uuid, conversation: Conversation): Boolean
        = mutations.saveIfSessionTracked(conversationId, conversation)

    suspend fun saveConversation(conversationId: Uuid, conversation: Conversation)
        = mutations.saveConversation(conversationId, conversation)

    /** Saves the conversation as it is now, never an older copy (see the controller). */
    suspend fun saveLiveState(conversationId: Uuid) = mutations.saveLiveState(conversationId)

    /** See [ChatConversationMutationController.saveSettledState]. */
    internal suspend fun saveSettledState(conversationId: Uuid) = mutations.saveSettledState(conversationId)


    suspend fun stripDailyBriefPrompt(conversationId: Uuid, title: String)
        = mutations.stripDailyBriefPrompt(conversationId, title)

    suspend fun stripCronDeliveryDirective(conversationId: Uuid)
        = mutations.stripCronDeliveryDirective(conversationId)

    fun peekConversationState(conversationId: Uuid): Conversation?
        = mutations.peekConversationState(conversationId)

    fun translateMessage(
        conversationId: Uuid,
        message: UIMessage,
        targetLanguage: Locale
    )
        = mutations.translateMessage(conversationId, message, targetLanguage)

    suspend fun editMessage(
        conversationId: Uuid,
        messageId: Uuid,
        parts: List<UIMessagePart>
    )
        = mutations.editMessage(conversationId, messageId, parts)

    suspend fun forkConversationAtMessage(
        conversationId: Uuid,
        messageId: Uuid
    ): Conversation
        = mutations.forkConversationAtMessage(conversationId, messageId)

    suspend fun askPanel(prompt: String, modelIds: List<Uuid>): List<PanelAnswer>
        = mutations.askPanel(prompt, modelIds)

    suspend fun askPanel(
        thread: List<PanelTurn>,
        prompt: String,
        modelIds: List<Uuid>,
    ): List<PanelAnswer>
        = mutations.askPanel(thread, prompt, modelIds)

    suspend fun selectMessageNode(
        conversationId: Uuid,
        nodeId: Uuid,
        selectIndex: Int
    )
        = mutations.selectMessageNode(conversationId, nodeId, selectIndex)

    suspend fun deleteMessage(
        conversationId: Uuid,
        messageId: Uuid,
        failIfMissing: Boolean = true,
    )
        = mutations.deleteMessage(conversationId, messageId, failIfMissing)

    suspend fun deleteMessage(
        conversationId: Uuid,
        message: UIMessage,
    )
        = mutations.deleteMessage(conversationId, message)

    fun clearTranslationField(conversationId: Uuid, messageId: Uuid)
        = mutations.clearTranslationField(conversationId, messageId)

    /**
     * Stops [conversationId]'s generation, its long task and its sub-agents. With [aheadOf] (a
     * Telegram /stop or /new handled while that chat's turn answers a message sent after the command,
     * a backlog): only what runs ahead of that message, and nothing once the message has started (its
     * own generation is the one running then, and what ran ahead of it has ended). Its message, when
     * it waits in the queue, goes on: the stop pauses the queue, and it is resumed for it once the
     * stopped jobs have ended, as the message would have resumed it had it been sent after the stop.
     * Returns whether anything was stopped.
     */
    internal suspend fun stopGeneration(conversationId: Uuid, aheadOf: TurnTicket?): Boolean {
        // Cancel BEFORE the mutex so the cancelled coroutines can drain their own writes
        // (which may try to acquire the same mutex via their save path). Also pause the
        // message queue so nothing auto-dispatches into the conversation we're stopping.
        val session = getOrCreateSession(conversationId)
        val jobs = synchronized(session) {
            // Checked with the cancel, under the lock the message's dispatch takes: no job of its own
            // starts in between.
            if (aheadOf != null && (aheadOf.started.isCompleted || session.submittingMessage?.ticket === aheadOf)) return false
            endLongTask(conversationId)
            session.messageQueue.pause()
            session.cancelJobs()
        }
        // A single Stop must also take down this conversation's sub-agents: the registry
        // cancels their jobs, and the engine marks each run + its ledger row `cancelled`
        // from its own completion path. Before this the cascade existed only in the
        // Telegram /stop handler, so an in-app Stop left sub-agents running and spending.
        // It runs before the join, so a turn blocked in a tool cannot hold it back.
        val helpers = runCatching { subAgentRegistry.cancelAllForParent(conversationId.toString()) }
            .onFailure { Log.w(TAG, "stopGeneration: sub-agent cascade failed", it) }
            .getOrDefault(0)

        // The join is bounded: a tool blocked in IO cannot be interrupted and used to keep
        // Stop (and the notification's goAsync Stop) waiting until its call timed out. Past
        // STOP_JOIN_TIMEOUT_MS the pending-tool repair runs from appScope once the job ends.
        // Join and repair both run under NonCancellable: stopGeneration runs on viewModelScope,
        // and navigating away right after Stop cancels it mid-join.
        val joined = joinThenRepair(jobs, STOP_JOIN_TIMEOUT_MS, appScope) {
            approval.repairPendingTools(conversationId)
            if (aheadOf != null) resumeQueueFor(conversationId, aheadOf)
        }
        if (!joined) Log.w(TAG, "stopGeneration: $conversationId still busy after ${STOP_JOIN_TIMEOUT_MS}ms; repair deferred")

        // A stop from the notification (or anywhere) also clears the
        // ongoing live-update chip so the shade never shows a turn that already ended.
        runCatching { notifications.cancelLiveUpdateNotification(conversationId) }
        // The widget's status line follows the stop.
        runCatching { me.rerere.rikkahub.widget.QuickAskWidgetProvider.notifyStateChanged(context) }
        return jobs.isNotEmpty() || helpers > 0
    }

    suspend fun stopGeneration(conversationId: Uuid) {
        stopGeneration(conversationId, aheadOf = null)
    }

    /** Resumes the queue for [ticket]'s message when it waits there, and dispatches it. */
    private fun resumeQueueFor(conversationId: Uuid, ticket: TurnTicket) {
        val session = sessions[conversationId] ?: return
        val waits = synchronized(session) {
            session.messageQueue.state.value.messages.any { it.ticket === ticket }
                .also { if (it) session.messageQueue.resume() }
        }
        if (waits) dispatchNextQueuedMessage(conversationId)
    }

}


/**
 * SOTA plan 11 - the per-model message list for one panel question: the model's OWN prior
 * Q/A pairs (turns it failed are skipped), newest-first within the turn/char caps, then the
 * new question. Pure, so the thread assembly is unit-testable without the service.
 */
internal fun panelMessagesFor(
    thread: List<ChatService.PanelTurn>,
    prompt: String,
    modelLabel: String,
    maxTurns: Int = PANEL_THREAD_MAX_TURNS,
    maxChars: Int = PANEL_THREAD_MAX_CHARS,
): List<UIMessage> {
    val picked = ArrayDeque<Pair<String, String>>()
    var budget = maxChars
    for (turn in thread.asReversed()) {
        if (picked.size >= maxTurns) break
        val answer = turn.answers.firstOrNull { it.model == modelLabel && !it.text.isNullOrBlank() } ?: continue
        val q = turn.question.take(4_000)
        val a = answer.text!!.take(4_000)
        if (budget < q.length + a.length) break
        budget -= q.length + a.length
        picked.addFirst(q to a)
    }
    return buildList {
        picked.forEach { (q, a) ->
            add(UIMessage.user(q))
            add(UIMessage.assistant(a))
        }
        add(UIMessage.user(prompt))
    }
}

/**
 * Runs [register] now when on the main thread, else posts it there with [post]. ChatService
 * registers its process-lifecycle observer this way so it can be constructed from any thread.
 */
internal fun registerOnMain(isMain: Boolean, register: () -> Unit, post: (() -> Unit) -> Unit) {
    if (isMain) register() else post(register)
}
