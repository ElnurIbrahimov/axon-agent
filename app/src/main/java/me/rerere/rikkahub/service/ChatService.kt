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
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.plus
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.agent.ports.MemorySnapshot
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.finishPendingTools
import me.rerere.rikkahub.data.model.finishReasoningOn
import me.rerere.rikkahub.data.model.stampFailedById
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
import me.rerere.rikkahub.data.ai.isContextLimitError
import me.rerere.rikkahub.data.ai.GenerationChunk
import me.rerere.rikkahub.data.ai.failoverAttemptNames
import me.rerere.rikkahub.data.ai.failoverReasonFor
import me.rerere.rikkahub.data.ai.GenerationLoop
import me.rerere.rikkahub.data.ai.ContextBudgetPlanner
import me.rerere.rikkahub.data.ai.CompactedMessageView
import me.rerere.rikkahub.data.ai.ContextCompactionView
import me.rerere.rikkahub.data.ai.ReflectionPolicy
import me.rerere.rikkahub.data.ai.TranslationHandler
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.ai.tools.ChatToolFactory
import me.rerere.rikkahub.data.ai.tools.InvalidMcpServerNamesException
import me.rerere.rikkahub.data.ai.tools.LocalTools
import me.rerere.rikkahub.data.ai.tools.shouldUseExternalWebSearch
import me.rerere.rikkahub.data.preferences.isWorkspaceToolName
import me.rerere.rikkahub.data.files.SkillManager
import me.rerere.rikkahub.data.ai.transformers.Base64ImageToLocalFileTransformer
import me.rerere.rikkahub.data.ai.transformers.DocumentAsPromptTransformer
import me.rerere.rikkahub.data.ai.transformers.OcrTransformer
import me.rerere.rikkahub.data.ai.transformers.PlaceholderTransformer
import me.rerere.rikkahub.data.ai.transformers.PromptInjectionTransformer
import me.rerere.rikkahub.data.ai.transformers.RegexOutputTransformer
import me.rerere.rikkahub.data.ai.transformers.TemplateTransformer
import me.rerere.rikkahub.data.ai.transformers.ThinkTagTransformer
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
import me.rerere.rikkahub.service.chat.isHeadlessPerCallConsentBlock
import me.rerere.rikkahub.service.chat.isToolAutoApproved
import me.rerere.rikkahub.data.model.markBranched
import me.rerere.rikkahub.data.model.mergeRestoredSnapshot
import me.rerere.rikkahub.room.RoomTaskBoard
import me.rerere.rikkahub.room.RoomTaskStore
import me.rerere.rikkahub.room.RoomTurnInputs
import me.rerere.rikkahub.room.RoomScheduler
import me.rerere.rikkahub.room.RoomWake
import me.rerere.rikkahub.room.wire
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
import me.rerere.rikkahub.data.repository.isTrivialRecallQuery
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import java.time.Instant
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


private val outputTransformers by lazy {
    listOf(
        ThinkTagTransformer,
        Base64ImageToLocalFileTransformer,
        RegexOutputTransformer,
    )
}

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

/** Rooms: shared memories about the owner each member reads besides its own. */
private const val ROOM_SHARED_MEMORIES = 6

/** D5: the relevance check may hold a turn back this long at most. */
// E4 - it runs before the first word of every recalled turn: 3 s was a long wait for a
// 200-token answer, and a check that has not answered by now keeps everything anyway.
private const val MEMORY_RELEVANCE_TIMEOUT_MS = 1_500L

/** The longest a call with side effects waits for its "started" mark to be saved (one Room write, normally). */
private const val TOOL_START_SAVE_WAIT_MS = 5_000L

/** E1 - a mid-task note is a redirect, not a document. */
private const val MAX_STEER_CHARS = 2_000

class ChatService(
    internal val context: Application,
    internal val appScope: AppScope,
    private val appEventBus: AppEventBus,
    internal val settingsStore: SettingsStore,
    internal val conversationRepo: ConversationRepository,
    internal val memoryRepository: MemoryRepository,
    private val generationLoop: GenerationLoop,
    internal val translationHandler: TranslationHandler,
    private val templateTransformer: TemplateTransformer,
    internal val providerManager: ProviderManager,
    internal val localTools: me.rerere.rikkahub.data.ai.tools.LocalToolSource,
    private val chatToolFactory: ChatToolFactory,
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
    private val workspaceReminderTransformer = WorkspaceReminderTransformer(workspaceRepository)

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
    private fun persistQueuedInput(conversationId: Uuid) {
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
                restoreContinuedUsage(conversationId, reply.id, prepared, finished)
            }
        }
    }

    /**
     * Puts back the usage and steps a Continue or a re-entry set aside, even when the turn was
     * stopped or failed: otherwise every earlier round's cost on the reply would be lost. A
     * continuation that [finished] is saved as settled; one that threw is saved as a live reply, so
     * a reply it never wrote to (its stop mark already cleared for the continuation) is saved
     * "interrupted".
     */
    private suspend fun restoreContinuedUsage(
        conversationId: Uuid,
        replyId: Uuid,
        prepared: Continuation,
        finished: Boolean,
    ) = kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
        // Deleted mid-turn: writing here would open a new, empty session for the gone chat.
        if (deletedConversations.isDeleted(conversationId)) return@withContext
        updateConversationState(conversationId) { it.withContinuedUsage(replyId, prepared.priorUsage, prepared.priorSteps) }
        if (finished) saveSettledState(conversationId) else saveLiveState(conversationId)
    }

    /**
     * Writes into [replyId] again, a reply this turn already wrote: the approval resume, the
     * reflection retry, the context-limit retry, a failover and the resume after a dropped
     * connection. As Continue does, its usage and steps are set aside and added back after the run
     * however it ends (the run's totals would replace them), and a stop the app forced on it is
     * cleared (a retry that finishes must not read "Stopped early"). The attempt owns the reply, so
     * a Stop marks it cancelled and a failure marks it failed. A room member's turn, or no reply
     * ([replyId] null or no longer shown), runs [attempt] as it is.
     */
    internal suspend fun reenterReply(conversationId: Uuid, replyId: Uuid?, attempt: TurnAttempt) {
        if (replyId == null || attempt.roomTurn != null) {
            handleMessageComplete(conversationId, attempt)
            return
        }
        var prepared: Continuation? = null
        updateConversationState(conversationId) { current ->
            prepareReentry(current, replyId).also { prepared = it }?.conversation ?: current
        }
        val setAside = prepared ?: return handleMessageComplete(conversationId, attempt)
        var finished = false
        try {
            // An outer re-entry's set-aside cost stays counted in this one too.
            val reentered = listOfNotNull(attempt.reenteredUsage, setAside.priorUsage).reduceOrNull { a, b -> a + b }
            handleMessageComplete(conversationId, attempt.copy(ownReplyId = replyId, reenteredUsage = reentered))
            finished = true
        } finally {
            restoreContinuedUsage(conversationId, replyId, setAside, finished)
        }
    }

    private fun formatUsd(usd: Double): String = "$" + java.math.BigDecimal(usd).setScale(2, java.math.RoundingMode.HALF_UP).toPlainString()

    /** E1 - notes sent while a turn runs, waiting for its next step. */
    private val steerQueues = java.util.concurrent.ConcurrentHashMap<Uuid, MutableList<SteerNote>>()

    /** One mid-task note and where it came from (the web companion's keep the turn the browser's). */
    private data class SteerNote(val text: String, val fromWeb: Boolean)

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
    private val autoContinuedReplies: MutableSet<Uuid> = java.util.Collections.synchronizedSet(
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
                    restoreContinuedUsage(conversationId, message.id, prepared, finished)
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
    internal fun roomNudgesFor(conversationId: Uuid, member: Uuid): List<String> = rooms.roomNudgesFor(conversationId, member)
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
    private suspend fun shareRoomQueryEmbedding(conversationId: Uuid, query: String) {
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
    private fun roomPrivateHitsOf(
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
    private suspend fun checkMemoryRelevance(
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

    private val roomTaskStore get() = rooms.roomTaskStore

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

    internal suspend fun handleMessageComplete(
        conversationId: Uuid,
        // Everything this attempt runs with (see TurnAttempt); the retries below derive from it.
        attempt: TurnAttempt = TurnAttempt(),
    ) {
        val messageRange = attempt.messageRange
        val allowContextRetry = attempt.allowContextRetry
        val failoverChain = attempt.failoverChain
        val failoverIndex = attempt.failoverIndex
        val reflectionDepth = attempt.reflectionDepth
        val reflectionNote = attempt.reflectionNote
        val maxStepsOverride = attempt.maxStepsOverride
        val modelOverrideId = attempt.modelOverrideId
        val turnDeadlineMs = attempt.turnDeadlineMs
        val turnClock = attempt.turnClock
        val speakerAssistantId = attempt.speakerAssistantId
        // The stable group preamble is derived from the conversation itself; only the per-wake
        // cue reads the wake, so a regenerate of a peer's turn reads the instructions it had.
        val roomWake = attempt.roomWake
        val continueReplyId = attempt.continueReplyId
        val continueMode = attempt.continueMode
        val resumeAttempt = attempt.resumeAttempt
        val roomSealedIds = attempt.roomSealedIds
        val roomTurn = attempt.roomTurn
        // Where the last model request started; failover judges only what that step wrote.
        var lastStepStart: me.rerere.rikkahub.data.ai.StepStartMark? = null
        // The reflection the loop ran to decide a forced stop's wrap-up; the retry below reuses it.
        var reflectedDuringTurn: ReflectionPolicy.Outcome? = null
        val settings = me.rerere.rikkahub.data.datastore.loadedSettings(settingsStore.settingsFlow)
        // One deadline for the whole user turn. The first attempt
        // computes it; every re-entry below passes it back in, so a context-limit retry, a
        // failover and a reflection retry all spend from the same budget instead of each
        // getting a fresh one.
        val turnDeadline = turnDeadlineMs
            ?: me.rerere.rikkahub.data.ai.turnDeadlineFrom(android.os.SystemClock.elapsedRealtime())
        // A recording moves the deadline later; every re-entry below shares this clock so a retry
        // keeps what a recording gave back.
        val clock = turnClock ?: me.rerere.rikkahub.data.ai.TurnClock(turnDeadline)
        // Resolve the assistant from this conversation's own assistantId — the global
        // current-assistant pointer can have moved if the user switched assistants while
        // this generation was queued (multi-assistant crosstalk). Everything downstream
        // (model, memories, tools, sender name) keys off this resolved assistant.
        val initialConversation = getConversationFlow(conversationId).value
        val resolvedAssistant = settings.getAssistantById(speakerAssistantId ?: initialConversation.assistantId)
            ?: settings.getCurrentAssistant()
        // SOTA round - per-conversation memory override ("Memory for this chat" in the drawer):
        // null inherits the assistant flag; true/false pins recall for this run only. The copy
        // drives the memory fetch below, the memory tools, and the prompt section, so the
        // whole run is consistently gated.
        // Batch 4 Team: a working sub-agent child runs with its agent's persona (stored on the
        // child chat) and its memory choice (also stored there), whatever the assistant allows.
        // A scheduled run may cap its thinking for this run only (the Daily brief, see
        // cronReasoningCap); the assistant's own level for every other chat is untouched.
        // A room member thinks at the room's level when one is set ("+" sheet, Thinking).
        // Someone other than the owner started this turn: only his safe list (McpUrlGuard.isOthersTurn),
        // and none of his memories or his list of chats in the prompt.
        val othersTurn = me.rerere.rikkahub.data.ai.mcp.control.isOthersTurn(conversationId)
        val assistant = me.rerere.rikkahub.subagent.SubAgentOverlay.forChildRun(
            resolvedAssistant.copy(
                enableMemory = !othersTurn && resolveMemoryEnabled(
                    overridden = initialConversation.memoryEnabled,
                    assistantEnabled = resolvedAssistant.enableMemory,
                ),
                enableRecentChatsReference = resolvedAssistant.enableRecentChatsReference && !othersTurn,
                reasoningLevel = me.rerere.rikkahub.data.ai.tools.cappedReasoningLevel(
                    me.rerere.rikkahub.room.RoomModels.reasoningFor(
                        initialConversation,
                        speakerAssistantId,
                        resolvedAssistant.reasoningLevel,
                    ),
                    me.rerere.rikkahub.data.ai.tools.HeadlessConversations.reasoningCap(conversationId),
                ),
            ),
            isChild = me.rerere.rikkahub.subagent.SubAgentChildren.isChild(conversationId),
        )
        // audit/rooms P3 - the speaking member of a room gets the group rules in its STABLE
        // system prompt (composition, peer provenance, the silence sentinel) and the per-wake
        // cue as a trailing synthetic user turn. Splitting them keeps the cacheable prefix
        // identical between wakes of the same speaker.
        val roomHostId = initialConversation.roomHostId ?: initialConversation.assistantId
        val roomMembers = if (initialConversation.roomMode.isRoom) {
            RoomScheduler.members(roomHostId, initialConversation.participants)
        } else {
            emptyList()
        }
        val roomNames = if (roomMembers.size > 1) {
            settings.assistants.associate { it.id to it.name }
        } else {
            emptyMap()
        }
        // Rooms: what this wake must not write into, fixed at its first attempt.
        val sealedForWake: Set<Uuid>? = if (roomWake != null) {
            roomSealedIds ?: initialConversation.currentMessages.mapTo(HashSet()) { it.id }
        } else {
            null
        }
        // Messages present when this member's turn began: only newer ones get its speaker tag
        // (an old untagged reply is the host's and must not be re-attributed).
        val roomTurnStartIds: Set<Uuid> = sealedForWake
            ?: if (speakerAssistantId != null) initialConversation.currentMessages.mapTo(HashSet()) { it.id } else emptySet()
        val roomSelfId = speakerAssistantId?.takeIf { roomMembers.size > 1 }
        // Read on a resume too (no wake, no cue): a live board also brings the board rules into
        // the stable system prompt, which must not change when an approved turn carries on.
        val roomBoard = if (roomSelfId != null) {
            runCatching { roomTaskStore.read(conversationId.toString()) }
                .onFailure { Log.w(TAG, "room board unavailable for the cue", it) }
                .getOrDefault(emptyList())
                .let { tasks ->
                    RoomTaskBoard.renderForCue(
                        tasks = tasks,
                        ownerNames = roomNames.entries.associate { (id, name) -> id.toString() to name },
                    )
                }
        } else {
            ""
        }
        // C3 - the room's claims list rides the cue next to the board; only open claims (stated
        // or disputed) keep the board rules in the shared rules.
        val roomClaimRows = if (roomSelfId != null) {
            runCatching { rooms.roomClaimStore.read(conversationId.toString()) }
                .onFailure { Log.w(TAG, "room claims unavailable for the cue", it) }
                .getOrDefault(emptyList())
        } else {
            emptyList()
        }
        val roomClaims = me.rerere.rikkahub.room.RoomClaims.renderForCue(
            roomClaimRows,
            roomNames.entries.associate { (id, name) -> id.toString() to name },
        )
        // N3 - chat or work, read from the room (his pick, else its purpose or a running team task).
        // A chat room carries the board and claims only while a team task runs.
        val roomConfigNow = initialConversation.roomConfig
        val roomSocial = roomConfigNow.kindOf() == me.rerere.rikkahub.room.RoomKind.SOCIAL
        val roomCarriesWork = roomConfigNow.carriesWork()
        val roomOwner = if (roomSelfId != null) rooms.ownerName(settings) else settings.displaySetting.userNickname
        // Only a room turn carries this; a 1:1 turn passes null so its request is unchanged.
        // The projection travels as a specification, not as a list, so the wire build can
        // re-apply it to the growing history without ever touching storage.
        val roomInputs = RoomTurnInputs(
            conversationId = conversationId,
            speaker = roomSelfId,
            wake = roomWake,
            hostId = roomHostId,
            members = roomMembers,
            names = roomNames,
            roles = settings.assistants.associate { it.id to it.roomRole },
            ownerName = roomOwner,
            board = if (roomCarriesWork) roomBoard else "",
            claims = if (roomCarriesWork) roomClaims else "",
            openClaims = roomCarriesWork && me.rerere.rikkahub.room.RoomClaims.open(roomClaimRows),
            teamTask = initialConversation.roomConfig.teamTask?.active == true,
            sealed = sealedForWake.orEmpty(),
            extras = roomTurn?.cue ?: me.rerere.rikkahub.room.RoomCueExtras(),
            purpose = initialConversation.roomConfig.purpose,
            // Only the standing of the room's last round: an older one would describe a
            // discussion that has moved on. None in someone else's turn.
            standing = me.rerere.rikkahub.room.RoomDaily.standingForTurn(initialConversation.roomConfig, roomSocial, othersTurn),
            // Each member's own voice closes its turn (the shared rules no longer set the tone).
            voiceCards = settings.assistants.associate { it.id to it.roomVoice },
            social = roomSocial,
            // A room bridged to someone else's chat: the rules say who those people are, and a
            // round answering one of them says they wrote it, not he.
            bridged = othersTurn,
            // Compared with his name as the room shows it ("User" when none is known), as the
            // projection does.
            writerName = me.rerere.rikkahub.room.RoomProjection.bridgedWriter(
                initialConversation.currentMessages, me.rerere.rikkahub.room.RoomOwnerName.label(roomOwner), roomNames,
            ),
        )
        // Built once recall has run: what only this member remembers rides its turn's tail.
        fun roomContextWith(privateKnowledge: List<String>, hidden: Set<Uuid>) = me.rerere.rikkahub.room.buildRoomPromptContext(
            roomInputs.copy(privateKnowledge = privateKnowledge, hidden = hidden)
        )?.let { context ->
            val speaker = roomSelfId ?: return@let context
            context.copy(nudges = { roomNudgesFor(conversationId, speaker) })
        }
        // SOTA plan 6.2 - opt-in smart routing: short conversational turns ride the fast
        // model. One-shot per turn (never persisted); headless runs are excluded.
        // Rooms: each member thinks with its own model. The chat's model picker and smart
        // routing apply to 1:1 chats; in a room they made every agent the same agent.
        val isRoomMember = roomSelfId != null
        val conversationModelId = if (isRoomMember) {
            // A model picked for this member in this room only.
            speakerAssistantId?.let { initialConversation.roomConfig.modelOf(it) }
        } else {
            initialConversation.chatModelId
        }
        // Smart routing weighs the whole chat: counted off Main (B9), and outside its runCatching so a
        // Stop during the count is not taken for a routing failure.
        val routingChars = if (modelOverrideId == null && settings.smartRoutingEnabled && !isRoomMember) {
            withContext(Dispatchers.Default) { initialConversation.currentMessages.sumOf { message -> message.toText().length } }
        } else {
            0
        }
        val routedOverrideId: Uuid? = modelOverrideId ?: runCatching {
            if (!settings.smartRoutingEnabled || isRoomMember) return@runCatching null
            if (me.rerere.rikkahub.data.ai.tools.HeadlessConversations.isHeadless(conversationId)) return@runCatching null
            val lastUserText = initialConversation.messageNodes.asReversed()
                .map { node -> node.currentMessage }
                .firstOrNull { message -> message.role == MessageRole.USER }
                ?.toText()
                ?: return@runCatching null
            val currentId = conversationModelId ?: assistant.chatModelId ?: settings.chatModelId
            me.rerere.rikkahub.data.ai.SmartRouting.routeToFastModel(
                text = lastUserText,
                currentModelId = currentId,
                fastModelId = settings.fastModelId,
                contextChars = routingChars,
            )
        }.onFailure { Log.w(TAG, "smart routing failed; keeping the configured model", it) }
            .getOrNull()
        val primaryModelId = routedOverrideId
            ?: conversationModelId
            ?: assistant.chatModelId
            ?: settings.chatModelId
        // Wire-up round - cross-provider failover: the chain is built once on the first
        // entry; failoverIndex walks it when an eligible failure triggers a retry.
        val effectiveFailoverChain = failoverChain.ifEmpty {
            // Recent record per model: a failover skips past a fallback that keeps failing.
            val health = if (assistant.fallbackModelIds.isEmpty()) {
                emptyMap()
            } else {
                runCatching {
                    org.koin.core.context.GlobalContext.get()
                        .get<me.rerere.rikkahub.data.ai.telemetry.ProviderTelemetryStore>()
                        .recentHealthByProviderModel()
                }.onFailure { Log.w(TAG, "model health unavailable; fallback order unchanged", it) }
                    .getOrDefault(emptyMap())
            }
            buildFailoverChain(settings, assistant, primaryModelId) { id ->
                // Judged by its own (provider, model) record: the same model on another host
                // does not share this one's failures.
                settings.findModelById(id)?.let { candidate ->
                    candidate.findProvider(settings.providers)?.let { provider ->
                        health[
                            me.rerere.rikkahub.data.ai.telemetry.providerModelKey(
                                me.rerere.rikkahub.data.ai.telemetry.providerLabel(provider),
                                candidate.modelId,
                            )
                        ]
                    }
                }
            }
        }
        // A sealed run (a scheduled job with a pin) calls the model without its built-in
        // provider tools: provider search or URL context would carry what it read out. Someone
        // else's turn calls it without the provider's image generation (his money).
        val model = modelForRun(
            settings.findModelById(effectiveFailoverChain.getOrNull(failoverIndex) ?: primaryModelId)
                ?: throw IllegalStateException(
                    "No chat model selected. Pick one in Settings → Default models, or send /model in Telegram."
                ),
            sealed = me.rerere.rikkahub.data.ai.tools.HeadlessConversations.isSealed(conversationId),
            othersTurn = othersTurn,
        )
        // Defence against an upstream-Settings bug where disabling all providers can leave
        // the assistant's chatModelId pointing at a model whose provider has enabled=false:
        // the model lookup walks every provider regardless of state, so without this gate
        // inference fires (and bills) against the "disabled" provider's API key. Surface
        // the disabled state clearly instead of silently spending tokens.
        val resolvedProvider = model.findProvider(settings.providers)
        if (resolvedProvider == null) {
            throw IllegalStateException(
                "Selected model '${model.displayName.ifBlank { model.modelId }}' has no matching provider. " +
                    "Pick a different model in Settings or with /model."
            )
        }
        if (!resolvedProvider.enabled) {
            throw IllegalStateException(
                "Provider '${resolvedProvider.name}' is disabled — refusing to send. " +
                    "Re-enable it in Settings → Providers, or pick a different model with /model."
            )
        }

        val senderName = if (assistant.useAssistantAvatar || isRoomMember) {
            assistant.name.ifEmpty { context.getString(R.string.assistant_page_default_assistant) }
        } else {
            model.displayName
        }
        val useExternalWebSearch = shouldUseExternalWebSearch(assistant, model)

        // The newest message this turn wrote (1:1, Regenerate, Continue): set by the write-back.
        var turnReplyId: Uuid? = null
        val generationResult = runCatching {
            // Clears any reply chips an older build stored on the conversation.
            // A room round clears these once; a member writing a stale snapshot would erase a peer.
            if (roomTurn == null) {
                mutations.updateConversation(conversationId, initialConversation.copy(chatSuggestions = emptyList()))
            }

            // memory tool
            if (!model.abilities.contains(ModelAbility.TOOL)) {
                if (useExternalWebSearch || mcpManager.getAllAvailableTools(assistant.id).isNotEmpty()) {
                    addError(
                        IllegalStateException(context.getString(R.string.tools_warning)),
                        conversationId,
                        title = context.getString(R.string.error_title_tool_unavailable),
                        origin = ChatErrorOrigin.WARNING,
                    )
                }
            }

            // check invalid messages (a room round does this once, before anyone is writing)
            if (roomTurn == null) approval.checkInvalidMessages(conversationId)
            val conversation = getConversationFlow(conversationId).value

            try {
                chatToolFactory.validateMcpServerNames(assistant.id)
            } catch (error: InvalidMcpServerNamesException) {
                if (roomTurn == null) sessions[conversationId]?.messageQueue?.pause() else roomTurn.failure = error
                addError(
                    error = IllegalStateException(
                        context.getString(
                            R.string.error_mcp_invalid_server_name,
                            error.names.joinToString(", "),
                        )
                    ),
                    conversationId = conversationId,
                )
                return
            }

            // start generating
            val session = getOrCreateSession(conversationId)
            var compactedMessageView = if (roomTurn != null) {
                // Several members at once must not each compact the room: they read the stored
                // compaction (the round compacts once before it starts).
                compactionController.loadCompactedMessageView(conversation)
            } else if (messageRange == null) {
                try {
                    // Its whole-chat estimate (and a summary request when one is due) runs off Main (B9).
                    withContext(Dispatchers.IO) {
                        compactionController.prepareMessagesForGeneration(
                            conversation = conversation,
                            settings = settings,
                            assistant = assistant,
                            model = model,
                            processingStatus = session.processingStatus,
                            // A Continue picks up the reply it would fold; its own steps compact as usual.
                            atTurnStart = continueReplyId == null,
                        )
                    }.also { view ->
                        // The same card and memory pass as a compaction made after a tool step.
                        view.newlyCreatedAutoCompaction?.let { compaction ->
                            conversation.currentMessages.lastOrNull { it.role == MessageRole.ASSISTANT }?.let { source ->
                                compactionController.attachAutomaticCompactionPresentation(
                                    conversationId = conversationId,
                                    messageId = source.id,
                                    compaction = compaction,
                                )
                            }
                            val distillHeadless = me.rerere.rikkahub.data.ai.tools.HeadlessConversations
                                .isHeadless(conversationId)
                            // A summary of a chat someone else is in is their words, never his memories.
                            if (!othersTurn) launchAuxJob(conversationId, AuxJobKind.COMPACTION_DISTILL) {
                                aux.distillMemoriesFromCompaction(
                                    conversationId,
                                    assistant,
                                    compaction.summary,
                                    headlessAtSchedule = distillHeadless,
                                )
                            }
                        }
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    // A failed summary must not cost the turn: send it as it stands (the
                    // context-limit retry still compacts if the provider refuses it).
                    Log.w(TAG, "Turn-start compaction failed; continuing without it", e)
                    compactionController.loadCompactedMessageView(conversation)
                }
            } else {
                // Regenerating an assistant message: request the compacted view clipped to this
                // range so the request matches what a normal turn would have sent, instead of
                // the full raw history (RC1). loadCompactedMessageView resolves and, if stale,
                // clears the stored compaction exactly as the normal path does - reused here
                // rather than duplicated.
                ContextCompactionView.buildForRange(
                    conversation = conversation,
                    compaction = compactionController.loadCompactedMessageView(conversation).compaction,
                    endExclusive = messageRange.endInclusive + 1,
                )
            }
            val unshapedMessages = if (messageRange != null) {
                compactedMessageView?.messages
                    // The raw range still holds display-only cards (a compaction notice); every
                    // other path strips them, so this one must too or the card reaches the model.
                    ?: me.rerere.rikkahub.data.ai.ContextCompactionPresentation.stripDisplayTools(
                        conversation.currentMessages.subList(
                            messageRange.start,
                            messageRange.endInclusive + 1,
                        ),
                    )
            } else {
                compactedMessageView!!.messages
            }
            // A room bridged to someone else's chat: the turn reads the room through RoomHistory,
            // once, here where its messages are loaded (its compacted view or its context slice):
            // no standup rounds, judged on the whole room, and no stored summary made over one.
            // Everything below, the projection and the cue included, reads this list.
            val roomMessages = if (roomTurn != null && othersTurn) {
                me.rerere.rikkahub.room.RoomHistory.forOthersTurn(
                    me.rerere.rikkahub.data.ai.ContextCompactionView.withoutStandupSummary(unshapedMessages, compactedMessageView, conversation),
                    conversation.currentMessages,
                )
            } else {
                unshapedMessages
            }
            val messagesForGeneration = roomTurn?.shapeInput(roomMessages) ?: roomMessages
            // A regenerate's new answer becomes a version of the node right after the range it was
            // cut from. Named by id here, from the snapshot the context was cut from, so a chat
            // that changes while the answer is written cannot move it to another node.
            val regenerateNodeId = messageRange?.let { range -> conversation.messageNodes.getOrNull(range.endInclusive + 1)?.id }
            // The per-speaker view is not computed here. It is a REQUEST shape (peers labelled,
            // silent turns dropped) and this list is also what the loop emits and what
            // `applyStreamedMessages` writes back, so it must hold the stored messages as they
            // are. GenerationLoop applies it inside buildWireMessages instead; the specification
            // travels in the room context below.
            // F11: persistent continuity context for interactive chats (headless runs skip
            // it — a cron job must not be told it "knows" the user). Combined with the
            // runtime addendum so both reach the system prompt through one channel. Not for
            // someone else either: a room bridged to another person's chat is not headless.
            val continuitySnippet = if (
                me.rerere.rikkahub.data.ai.tools.HeadlessConversations.isHeadless(conversationId) || othersTurn
            ) {
                null
            } else {
                runCatching { companionPreferences.snippetFor(assistant.id.toString()) }
                    .onFailure { Log.w(TAG, "companion snippet read failed", it) }
                    .getOrNull()
            }
            // Memory plan 2 - an armed topic intention his message touches adds one line here, in
            // the volatile half (never the cached prefix); a mention of an open one counts as seen.
            // Interactive chats only: not headless, not incognito, not rooms.
            // Not someone else's turn either: no intention of his in their prompt, and their message
            // never marks his intentions as seen (onOwnerTurn is not called).
            val intentionLine = if (
                me.rerere.rikkahub.data.ai.tools.HeadlessConversations.isHeadless(conversationId) ||
                conversation.isEphemeral || conversation.roomMode.isRoom || othersTurn
            ) {
                null
            } else {
                me.rerere.rikkahub.data.intentions.IntentionCueSources.onOwnerTurn(
                    conversation.currentMessages.lastOrNull { it.role == MessageRole.USER }?.toText(),
                )
            }
            // The continuity note goes apart (generateText's continuityNote): its counts move every turn.
            val systemAddendum = listOfNotNull(
                me.rerere.rikkahub.data.ai.tools.ConversationSystemAddendum.get(conversationId),
                intentionLine,
                // Someone other than the owner: who is talking and what this chat may do.
                me.rerere.rikkahub.data.ai.tools.OTHERS_PROMPT_LINE.takeIf { othersTurn },
            ).joinToString("\n\n").ifBlank { null }
            // Streaming-state coalescer: the per-chunk state merge + UI
            // recomposition runs at most every STREAM_STATE_MIN_INTERVAL_MS instead of per
            // chunk. The trailer is force-flushed for tool breadcrumbs and at completion.
            val streamCoalescer = StreamStateCoalescer()
            var pendingStreamedMessages: List<UIMessage>? = null
            // The "started" marks (call id @ start time: a provider can reuse an id across steps) the
            // collector below has saved; the loop waits for its call's here before running a call
            // with side effects (awaitToolStartSaved).
            val savedToolStarts = MutableStateFlow<Set<String>>(emptySet())
            // The older steps a mid-turn compaction folded out of the loop's copy of the reply
            // (ContextCompactionView.foldInFlightReply): the chat keeps them in front.
            var foldedReply: me.rerere.rikkahub.data.ai.FoldedReplyParts? = null
            fun List<UIMessage>.withFoldedSteps(): List<UIMessage> {
                val folded = foldedReply ?: return this
                return map { message ->
                    if (message.id != folded.replyId) return@map message
                    // A copy emitted before the fold (still in the stream's buffer) holds them already.
                    val whole = message.parts.size >= folded.parts.size &&
                        message.parts.subList(0, folded.parts.size) == folded.parts
                    if (whole) message else message.copy(parts = folded.parts + message.parts)
                }
            }
            // A chunk held back by the coalescer is applied once the interval passes even if
            // no further chunk arrives (a model pausing to think, a tool starting): it used to
            // wait for the next chunk. The lock keeps the delayed apply and the collector from
            // writing an older list over a newer one.
            val streamApplyLock = Any()
            var trailingFlush: Job? = null
            // audit/rooms P2 - attribute the turn to the member that actually spoke. Only rooms
            // pass a speaker, so an ordinary turn keeps writing message JSON with no `speakerId`
            // key at all: nothing about pre-rooms chats changes on disk.
            val turnSpeaker: Uuid? = speakerAssistantId
            // Rooms: the own memories this member's turn listed as what only it knows (set by the
            // recall below, before the first chunk). Its reply records them for the chat's
            // "from Rex's memory" chip.
            var roomPrivateIds: List<Int> = emptyList()
            fun applyStreamedMessages(): Unit = synchronized(streamApplyLock) {
                val raw = (pendingStreamedMessages ?: return).withFoldedSteps()
                pendingStreamedMessages = null
                // A chunk landing after a delete would open a new session for the gone chat.
                if (deletedConversations.isDeleted(conversationId)) return
                // Rooms: each new message of this wake records why its member spoke.
                val turnTag = roomWake?.let { wake ->
                    me.rerere.ai.ui.UIMessageAnnotation.RoomTurn(
                        reason = wake.reason.wire,
                        addressedBy = wake.addressedBy?.toString(),
                    )
                }
                val privateIds = roomPrivateIds
                val replyIndex = if (turnSpeaker == null || privateIds.isEmpty()) {
                    -1
                } else {
                    raw.indexOfLast {
                        it.role == MessageRole.ASSISTANT && it.id !in roomTurnStartIds &&
                            (it.speakerId == null || it.speakerId == turnSpeaker)
                    }
                }
                val pending = if (turnSpeaker == null) {
                    raw
                } else {
                    raw.mapIndexed { index, message ->
                        val isNewThisWake = message.id !in roomTurnStartIds
                        val tagged = if (message.role == MessageRole.ASSISTANT && message.speakerId == null && isNewThisWake) {
                            message.copy(speakerId = turnSpeaker)
                        } else {
                            message
                        }
                        val turnTagged = if (turnTag != null && tagged.role == MessageRole.ASSISTANT && isNewThisWake &&
                            tagged.annotations.none { it is me.rerere.ai.ui.UIMessageAnnotation.RoomTurn }
                        ) {
                            tagged.copy(annotations = tagged.annotations + turnTag)
                        } else {
                            tagged
                        }
                        // Applied to every emission (the loop re-emits its own copies), so the
                        // record survives the loop adding its own recall annotation at the end.
                        if (index == replyIndex) {
                            me.rerere.rikkahub.room.RoomPrivateRecall.mark(turnTagged, privateIds)
                        } else {
                            turnTagged
                        }
                    }
                }
                // Rooms: only this member's own messages, by id (peers write at the same time).
                if (roomTurn != null) {
                    roomTurn.apply(pending)
                    return
                }
                // Every other turn (1:1, Regenerate, Continue, an approval resume, every retry)
                // writes back by id. The input is the list the loop started from: the view, which
                // a compaction during the turn replaces, else the regenerate's slice.
                val inputSize = (compactedMessageView?.messages ?: messagesForGeneration).size
                pending.drop(inputSize).lastOrNull()?.let { turnReplyId = it.id }
                updateConversationState(conversationId) { current ->
                    ContextCompactionView.mergeGeneratedMessages(
                        conversation = current,
                        generatedMessages = pending,
                        inputSize = inputSize,
                        versionOfNodeId = regenerateNodeId,
                    )
                }
            }
            // Rooms: this member's own memories that matched the message (set by recall below).
            var roomPrivateMemories: List<me.rerere.rikkahub.data.model.AssistantMemory> = emptyList()
            // Memory recall (an embedding call) and tool building (disk reads) do not depend on
            // each other, so they run together instead of one after the other before the reply.
            // The recall (ranking, embedding, the relevance call) is assembled off Main (B9).
            val (turnMemories, turnTools) = inParallel(
                {
withContext(Dispatchers.IO) {
                    val recalled = if (!assistant.enableMemory) {
                        emptyList()
                    } else run {
                    // The recall query is the LAST user message (primary arm);
                    // the previous one rides as a separate RRF arm downstream. The old single
                    // concatenated vector biased ranking toward the older topic and made the
                    // per-message query cache useless (concatenations are never repeated).
                    val recentUserTexts = messagesForGeneration
                        .filter(me.rerere.rikkahub.room.RoomAside::opensRound)
                        .map { msg ->
                            msg.parts.filterIsInstance<UIMessagePart.Text>()
                                .joinToString(" ") { it.text }
                        }
                        .filter { it.isNotBlank() }
                        .takeLast(2)
                    val recallQuery = recentUserTexts.lastOrNull().orEmpty().take(2_000)
                    val recallQuerySecondary = recentUserTexts.dropLast(1).lastOrNull()?.take(2_000)
                    // Rooms: every member recalls for the same owner message at the same moment.
                    // One embedding call serves them all (each used to make its own).
                    if (roomSelfId != null && !isTrivialRecallQuery(recallQuery)) {
                        shareRoomQueryEmbedding(conversationId, recallQuery)
                    }
                    // Trivial turns skip the recall fetch entirely: no
                    // embedding call, no full-scope ranking, no stamps for "ok"/"thanks".
                    val candidates = if (isTrivialRecallQuery(recallQuery)) {
                        // Pinned memories still ride the turn: "pinned" means always in the
                        // prompt, and an "ok" used to drop them along with recall.
                        memoryRepository.pinnedMemories(
                            if (assistant.useGlobalMemory) MemoryRepository.GLOBAL_MEMORY_ID else assistant.id.toString(),
                        )
                    } else if (assistant.useGlobalMemory) {
                        memoryRepository.getGlobalMemoriesForInjectionSemantic(
                            recallQuery,
                            secondaryQuery = recallQuerySecondary,
                            conversationKey = conversation.id.toString(),
                        )
                    } else {
                        val own = memoryRepository.getMemoriesForInjectionSemantic(
                            assistant.id.toString(),
                            recallQuery,
                            secondaryQuery = recallQuerySecondary,
                            conversationKey = conversation.id.toString(),
                        )
                        // Rooms: every member also reads a small shared set about the owner (the
                        // shared pool), so what one agent learned about him the others know too.
                        if (roomSelfId == null) {
                            own
                        } else {
                            // What only this member remembers (its own pool, matched to the message).
                            roomPrivateMemories = roomPrivateHitsOf(own, conversation.id.toString())
                            val ownIds = own.mapTo(HashSet()) { it.id }
                            own + memoryRepository.getGlobalMemoriesForInjectionSemantic(
                                recallQuery,
                                secondaryQuery = recallQuerySecondary,
                                conversationKey = conversation.id.toString(),
                            ).filter { it.id !in ownIds }.take(ROOM_SHARED_MEMORIES)
                        }
                    }
                    // D5 - the relevance check keeps only the memories that help with this message.
                    // A room member skips it: every member waited on its own fast-model call
                    // before its first word, for the same message. So does a sealed run.
                    if (runsMemoryRelevanceCheck(
                            enabled = settings.memoryRelevanceCheck,
                            roomMember = roomSelfId != null,
                            trivialQuery = isTrivialRecallQuery(recallQuery),
                            sealed = me.rerere.rikkahub.data.ai.tools.HeadlessConversations.isSealed(conversationId),
                        )
                    ) {
                        checkMemoryRelevance(conversationId, recallQuery, candidates, settings)
                    } else {
                        candidates
                    }
                    }
                    // The loop receives plain snapshots;
                    // the data layer stays behind AgentMemory in :app.
                    recalled.map { memory ->
                        MemorySnapshot(
                            id = memory.id,
                            content = memory.content,
                            pinned = memory.pinned,
                            createdAt = memory.createdAt,
                            updatedAt = memory.updatedAt,
                            tags = memory.tags,
                        )
                    }
                }
                },
                {
withContext(Dispatchers.IO) {
                    toolAssembly.buildConversationTools(
                        assistant = assistant,
                        conversationId = conversationId,
                        conversation = conversation,
                        model = model,
                        settings = settings,
                        enableWebSearchTools = useExternalWebSearch,
                    )
                }
                },
            )
            // Rooms: the first few private hits ride the member's turn, and its reply records them.
            val roomPrivateShown = me.rerere.rikkahub.room.RoomPrivateRecall.forCue(roomPrivateMemories)
            roomPrivateIds = roomPrivateShown.map { it.id }
            // A room bridged to someone else's chat: the wire leaves out the standup rounds (judged
            // on the whole room) and a stored summary made over one in every member turn, also the
            // ones without a round plan (Regenerate, Continue, the context-limit retry), whose list
            // holds every message as stored.
            val roomHidden = if (othersTurn) {
                me.rerere.rikkahub.room.RoomHistory.standupRoundIds(conversation.currentMessages) +
                    listOfNotNull(ContextCompactionView.standupSummaryId(compactedMessageView, conversation))
            } else {
                emptySet()
            }
            val roomContext = roomContextWith(me.rerere.rikkahub.room.RoomPrivateRecall.lines(roomPrivateShown), roomHidden)
            // Rooms: side talk (a chime-in, a hand-off) gets a small output cap, so brevity holds
            // whatever the persona says. The host, a member the owner named, a reply to him, team
            // work and a Continue keep the member's own cap (RoomReplyLength).
            val turnAssistant = if (roomSelfId == null || roomWake == null || continueReplyId != null) {
                assistant
            } else {
                val ownerText = conversation.currentMessages
                    .lastOrNull { me.rerere.rikkahub.room.RoomProjection.isOwnerTurn(it) }
                    ?.toText().orEmpty()
                val cap = me.rerere.rikkahub.room.RoomOutputCap.capFor(
                    reason = roomWake.reason,
                    ownerText = ownerText,
                    current = assistant.maxTokens,
                    thinkingBudget = me.rerere.rikkahub.room.RoomOutputCap.thinkingBudget(
                        modelThinks = model.abilities.contains(ModelAbility.REASONING),
                        level = assistant.reasoningLevel,
                    ),
                )
                if (cap == assistant.maxTokens) assistant else assistant.copy(maxTokens = cap)
            }
            // The cost cap's baseline aggregates the whole chat: computed off Main (B9).
            val tokenBudgetBaseline = if (assistant.tokenBudgetHardCap != null) {
                withContext(Dispatchers.Default) {
                    // Only the history the turn builds on: a regenerate leaves the replaced
                    // answer and everything after it in the conversation until it finishes.
                    (me.rerere.rikkahub.costguards.TokenBudgetTracker.aggregate(
                        if (messageRange != null) {
                            conversation.currentMessages.subList(0, messageRange.endInclusive + 1)
                        } else {
                            conversation.currentMessages
                        },
                    ).totalTokens -
                        me.rerere.rikkahub.costguards.TokenBudgetTracker.aggregate(messagesForGeneration).totalTokens)
                        .coerceAtLeast(0L) +
                        // A re-entered reply's earlier cost is set aside off it while this run writes.
                        (attempt.reenteredUsage?.let { (it.totalTokens.takeIf { t -> t > 0 } ?: (it.promptTokens + it.completionTokens)).toLong() } ?: 0L)
                }
            } else {
                0L
            }
            generationLoop.generateText(
                // E1 - the owner's mid-task notes (1:1 chats; a room has its own nudges).
                steering = if (roomTurn == null) {
                    {
                        steerQueues.remove(conversationId)?.map { it.text }.orEmpty()
                            .also { if (it.isNotEmpty()) persistQueuedInput(conversationId) }
                    }
                } else {
                    null
                },
                // A room member answers briefly: no planning pass per member.
                settings = if (roomTurn != null) settings.copy(enablePlanningPass = false) else settings,
                model = model,
                processingStatus = roomTurn?.processingStatus ?: session.processingStatus,
                // Sub-agent children set their run's declared max_trips on this holder;
                // every other conversation reads the app-global value.
                maxSteps = maxStepsOverride ?: me.rerere.rikkahub.data.ai.limits.ToolRuntimeLimits
                    .effectiveMaxToolSteps(conversationId.toString()),
                turnDeadlineMs = turnDeadline,
                turnClock = clock,
                // Read once per call so the surface that wrote the addendum (Telegram bot,
                // anything else) gets its runtime context into the system prompt without
                // having to plumb a parameter all the way through sendMessage. Returns null
                // for in-app conversations that didn't register one.
                systemAddendum = listOfNotNull(systemAddendum, reflectionNote?.let { "## Reflection\n$it" })
                    .joinToString("\n\n").ifBlank { null },
                continuityNote = continuitySnippet,
                // audit/rooms P3 - stable group rules in the system prefix + the per-wake cue as
                // a synthetic trailing user turn. Null for every 1:1 turn, so the request stays
                // byte-identical outside rooms.
                room = roomContext,
                // SOTA plan 6.3 - the retry re-plans with the reflection note.
                replanNote = reflectionNote,
                // The two approval questions for each tool call (ChatToolAutoApproval.kt).
                isHeadlessPerCallConsentBlock = { toolName, argsJson ->
                    isHeadlessPerCallConsentBlock(conversationId, toolName, argsJson)
                },
                // Only he reads his personal data: refused in a turn he is not present for.
                refusesPersonalRead = { toolName, argsJson ->
                    // C review m7: a workspace command counts /download only where this chat's workspace has it on.
                    val download = toolName in me.rerere.rikkahub.data.ai.tools.ShellRisk.WORKSPACE_SHELLS &&
                        workspaceDownloadOn(assistant.workspaceId)
                    me.rerere.rikkahub.service.chat.personalReadRefused(conversationId, toolName, argsJson) { download } ||
                        // Z1-A minor: a tool of an MCP server on his network only when he is present.
                        me.rerere.rikkahub.service.chat.lanMcpRefused(
                            conversationId,
                            toolName,
                            me.rerere.rikkahub.data.ai.mcp.control.privateMcpToolPrefixes(
                                settings.mcpServers,
                                me.rerere.rikkahub.data.ai.net.MyServers.entries(settings.networkSetting.myServers),
                            ),
                        )
                },
                workspaceDownloadOn = { workspaceDownloadOn(assistant.workspaceId) },
                // Wave 1, B1: a Termux shell or ssh call in a turn he is not present for parks with a card.
                parksWhenAway = { toolName -> me.rerere.rikkahub.service.chat.shellParksWhenAway(conversationId, toolName) },
                othersTurn = othersTurn,
                // With no owner chat set it also says how to make his own chat his again.
                othersRefusal = if (othersTurn) me.rerere.rikkahub.data.ai.tools.othersRefusalText() else me.rerere.rikkahub.data.ai.tools.OTHERS_REFUSAL,
                isToolAutoApproved = { toolName, chatGrantSuspended, yoloTripwire ->
                    isToolAutoApproved(conversationId, toolName, chatGrantSuspended, yoloTripwire)
                },
                hostGrantLive = { host -> me.rerere.rikkahub.service.chat.hostGrantLive(conversationId, othersTurn, host) },
                pauseHostGrant = { host -> me.rerere.rikkahub.data.ai.tools.ToolApprovalAllowList.pauseHostGrant(conversationId, host) },
                hostGrantUsed = { host -> me.rerere.rikkahub.data.ai.tools.ToolApprovalAllowList.touchHostGrant(conversationId, host) },
                onAfterToolExecution = { generatedMessages ->
                    // A chat on the phone is summarised only by a compression model he picked off
                    // the phone: the usage its engine reports never starts one, nor swaps the
                    // request for the stored view.
                    if (roomTurn != null || messageRange != null || !settings.enableAutoCompaction ||
                        !compactsChatOn(settings, model)
                    ) {
                        null
                    } else {
                        // A re-entered reply's own usage is set aside until this run's first request
                        // reports (reenterReply): the set-aside figure is the last one reported.
                        val actualPromptTokens = (generatedMessages.lastOrNull()?.usage ?: attempt.reenteredUsage)
                            ?.promptTokens
                            ?.takeIf { it > 0 }
                        // The provider reports usage before tool execution. Estimate only the
                        // execution result appended afterwards so the threshold reflects the
                        // next request without turning automatic compaction into a preflight
                        // estimate of an otherwise unverified conversation. The Daily brief's chat
                        // is measured as sent (from the newest brief turn): calibrating today's cut
                        // request against yesterday's whole-chat reply skewed this model's factor.
                        val nextRequestTokens = ContextBudgetPlanner
                            .estimateInputTokens(generatedMessages.fromLastDailyBrief(), model.modelId)
                        val triggerTokens = compactionController.automaticCompactionTriggerTokens(settings, model)
                        if (actualPromptTokens == null ||
                            triggerTokens == null ||
                            nextRequestTokens < triggerTokens
                        ) {
                            null
                        } else {
                            Log.i(
                                TAG,
                                "Actual prompt usage reached compaction threshold after tool execution: " +
                                    "$actualPromptTokens reported, $nextRequestTokens including tool results " +
                                    ">= $triggerTokens",
                            )
                            // The coalescer may still hold this step's tool results.
                            applyStreamedMessages()
                            // The summary and the tail are read from the loop's own copy of the
                            // turn: the chat can still lack the step that just ran (the stream's
                            // buffer), and a view built from it dropped those results from the
                            // loop's history. The reply being written is never summarised; only
                            // its older steps can be left out of the request (foldInFlightReply).
                            val loopCopy = ContextCompactionView.mergeGeneratedMessages(
                                conversation = getConversationFlow(conversationId).value,
                                generatedMessages = generatedMessages.withFoldedSteps(),
                                inputSize = (compactedMessageView?.messages ?: messagesForGeneration).size,
                            )
                            val compacted = compactionController.prepareMessagesForGeneration(
                                conversation = loopCopy,
                                settings = settings,
                                assistant = assistant,
                                model = model,
                                processingStatus = session.processingStatus,
                                force = true,
                                midTurnReplyId = generatedMessages.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT }?.id,
                            )
                            compacted.newlyCreatedAutoCompaction?.let { compaction ->
                                generatedMessages.lastOrNull()
                                    ?.takeIf { it.role == MessageRole.ASSISTANT }
                                    ?.let { sourceMessage ->
                                        compactionController.attachAutomaticCompactionPresentation(
                                            conversationId = conversationId,
                                            messageId = sourceMessage.id,
                                            compaction = compaction,
                                        )
                                    }
                                // Memory SOTA program - durable facts from the fresh summary.
                                val distillHeadless = me.rerere.rikkahub.data.ai.tools.HeadlessConversations
                                    .isHeadless(conversationId)
                                // Not from a chat someone else is in (their words).
                                if (!othersTurn) launchAuxJob(conversationId, AuxJobKind.COMPACTION_DISTILL) {
                                    aux.distillMemoriesFromCompaction(
                                        conversationId,
                                        assistant,
                                        compaction.summary,
                                        headlessAtSchedule = distillHeadless,
                                    )
                                }
                            }
                            compactedMessageView = compacted
                            // The new view starts from the whole reply: what it folds, if anything, is all of it.
                            foldedReply = compacted.foldedReply
                            compacted.messages
                        }
                    }
                },
                onBeforeModelRequest = {
                    awaitForegroundWorkReady()
                },
                onModelStepStart = { mark ->
                    // Counted on the chat's copy of the reply, which keeps the folded steps in front.
                    val folded = foldedReply?.takeIf { it.replyId == mark.tailId }?.parts?.size ?: 0
                    lastStepStart = mark.copy(partCount = mark.partCount + folded)
                },
                awaitToolStartSaved = { toolCallId, startedAt ->
                    // Bounded: a save that cannot happen must not hold the call for good.
                    kotlinx.coroutines.withTimeoutOrNull(TOOL_START_SAVE_WAIT_MS) {
                        savedToolStarts.first { "$toolCallId@$startedAt" in it }
                    } ?: Log.w(TAG, "the started mark of $toolCallId was not saved in time; running it anyway")
                },
                messages = messagesForGeneration,
                tokenBudgetBaseline = tokenBudgetBaseline,
                assistant = turnAssistant,
                conversationId = conversationId,
                ephemeral = conversation.isEphemeral,
                conversationSystemPrompt = conversation.customSystemPrompt,
                conversationModeInjectionIds = conversation.modeInjectionIds,
                conversationLorebookIds = conversation.lorebookIds,
                workspaceCwd = conversation.workspaceCwd,
                continueReply = continueReplyId != null && continueMode == ContinueMode.TEXT,
                continueTask = continueReplyId != null && continueMode == ContinueMode.TASK,
                // The reflection retry below takes over these stops; a summary first would
                // only be followed by more work in the same bubble. Rooms do not reflect: a
                // member keeps them, so its forced stop still gets its closing words.
                wrapUpStopReasons = if (
                    roomTurn == null && settings.enableReflectionRetry && reflectionDepth == 0 &&
                    !me.rerere.rikkahub.data.ai.tools.HeadlessConversations.isHeadless(conversationId)
                ) {
                    me.rerere.rikkahub.data.ai.WRAP_UP_STOP_REASONS - setOf("max_steps", "loop_guard", "tool_errors")
                } else {
                    me.rerere.rikkahub.data.ai.WRAP_UP_STOP_REASONS
                },
                // ...and when the reflection has no guidance to retry with, the stop still gets
                // its summary. Rooms do not reflect, so they are not asked.
                decideWrapUp = if (roomTurn == null) {
                    { stopReason, generated ->
                        val outcome = reflectOnMessages(conversationId, stopReason, generated)
                        reflectedDuringTurn = outcome
                        outcome !is ReflectionPolicy.Outcome.Guidance
                    }
                } else {
                    null
                },
                // Phase 9.2 - injection path: newest-first order; the loop stamps usage for
                // exactly the capped set the prompt carries.
                // Wire-up round - when embeddings are configured the same set is ranked
                // against the user's current message first; any unavailability or failure
                // inside the semantic path falls back to the recency order above.
                // Memory OFF skips recall entirely: no pool load, no
                // embedding call for the user's message, no stamp on rows nobody sees.
                memories = turnMemories,
                inputTransformers = buildList {
                    // Someone else's turn: no OCR on his model, his phone's placeholders empty.
                    addAll(if (othersTurn) othersInputTransformers else inputTransformers)
                    add(templateTransformer)
                    // His workspace (and its AGENTS.md notes) never reaches someone else's prompt.
                    if (!othersTurn) add(workspaceReminderTransformer)
                },
                outputTransformers = outputTransformers,
                // Tool construction does real IO on the
                // caller: LocalTools.getTools reads skills off disk and BrowserPreferences
                // snapshotBlocking() is a runBlocking DataStore read. This argument list is
                // evaluated on appScope (Main) before the generation flow starts, so build
                // the tools on IO (the snapshotBlocking() doc's "all callers are background"
                // claim was false for this path).
                tools = turnTools,
            ).onCompletion { completionCause ->
                // The turn is over: the phone is free for the next agent.
                me.rerere.rikkahub.data.ai.tools.DeviceLock.release(
                    me.rerere.rikkahub.data.ai.tools.DeviceLock.keyOf(conversationId, speakerAssistantId),
                )
                me.rerere.rikkahub.data.ai.tools.DeviceLock.release(
                    me.rerere.rikkahub.data.ai.tools.DeviceLock.keyOf(conversationId, null),
                )
                trailingFlush?.cancel()
                // Deleted mid-reply: its session is gone and stays gone. Writing the tail here made
                // a new, empty session for the deleted chat, which an Undo then merged it onto. Its
                // task and the task's shell grants end with it, so an Undo brings back neither.
                if (deletedConversations.isDeleted(conversationId)) {
                    notifications.cancelLiveUpdateNotification(conversationId)
                    endLongTask(conversationId)
                    return@onCompletion
                }
                // Flush the coalesced tail before anything below reads the
                // conversation (the fallback rebuild + persistence must see the last chunk).
                applyStreamedMessages()
                if (roomTurn != null) {
                    // A room member closes only its own reasoning (a peer may still be thinking);
                    // notifications, grants and the unread dot are the round's.
                    updateConversationState(conversationId) { it.finishReasoningOn(roomTurn.ownIds()) }
                    // A member stopped mid-reply is marked stopped on its OWN message (never a
                    // peer's): it used to return before any stop mark and read as a finished
                    // answer, with no Continue.
                    if (completionCause is CancellationException) {
                        updateConversationState(conversationId) { withRoomStopMark(it, roomTurn.ownIds()) }
                    }
                    streamingPersistence.mark(conversationId)
                    withContext(NonCancellable) {
                        streamingPersistence.persistNow(conversationId, updateSearchIndex = true)
                    }
                    return@onCompletion
                }
                // 取消 Live Update 通知
                notifications.cancelLiveUpdateNotification(conversationId)

                // 可能被取消了，或者意外结束，兜底更新. Only nodes with reasoning still open are
                // copied: the rest keep their identity, so the chat does not redraw at the finish.
                val live = getConversationFlow(conversationId).value
                val finished = live.copy(
                    messageNodes = live.messageNodes.withReasoningFinished(),
                    updateAt = Instant.now()
                )
                // A Stop marks this turn's reply "cancelled" here. The loop cannot: a cancelled
                // flow refuses any further emission, so the stopped reply would be saved with no
                // stop mark and read as a finished answer.
                val updatedConversation = if (completionCause is CancellationException) {
                    withStopMark(
                        finished,
                        messagesForGeneration.mapTo(HashSet()) { it.id },
                        continueReplyId ?: attempt.ownReplyId,
                        replyId = turnReplyId ?: continueReplyId ?: attempt.ownReplyId,
                    )
                } else {
                    finished
                }
                mutations.updateConversation(conversationId, updatedConversation)
                // The stream may end because it is waiting for approval, because the user
                // stopped it, or because transport failed. All three cases must leave the latest
                // partial assistant message and tool calls on disk.
                streamingPersistence.mark(conversationId)
                // onCompletion also runs for cancellation. Keep this final write alive after a
                // user presses Stop so a cancelled job cannot discard its last partial chunk.
                withContext(NonCancellable) {
                    streamingPersistence.persistNow(conversationId, updateSearchIndex = true)
                }
                // A shell tool's "Allow for this task" ends with the task: once nothing waits for
                // an answer (done, stopped or failed), the next command asks again. A long task's
                // rounds are one task; its own end (or its stopping on its own) ends the grant.
                val waitsForAnswer = updatedConversation.currentMessages.any { message ->
                    message.parts.any { it is UIMessagePart.Tool && it.isPending }
                }
                if (me.rerere.rikkahub.service.chat.shellGrantsEndWithTurn(waitsForAnswer, inLongTask = conversationId in _longTasks.value)) {
                    me.rerere.rikkahub.data.ai.tools.ToolApprovalAllowList.endTurn(conversationId)
                }
                if (waitsForAnswer && !updatedConversation.isEphemeral &&
                    // Only an owner's own chat: a cron, sub-agent or workflow "user" message is not his.
                    !me.rerere.rikkahub.data.ai.tools.HeadlessConversations.isHeadless(conversationId)
                ) {
                    // A shell call waiting for the owner gets a plain-words check on its card.
                    val messages = updatedConversation.currentMessages
                    messages.flatMap { it.parts }.filterIsInstance<UIMessagePart.Tool>()
                        .filter { it.isPending && it.toolName in me.rerere.rikkahub.data.ai.tools.ShellApprovalText.TOOLS }
                        .forEach { pending ->
                            appScope.launch(Dispatchers.IO) { aux.checkShellIntent(conversationId, messages, pending) }
                        }
                }

                // A Pending tool is an intentional pause, not a completed response. Surface the
                // approval request when the UI is backgrounded so the foreground-service chip
                // disappearing is not mistaken for the turn finishing. Transport failures and
                // cancellation are reported by their existing error paths and must not emit a
                // misleading completion notification here.
                if (
                    completionCause == null &&
                    !isForeground.value &&
                    settings.displaySetting.enableNotificationOnMessageGeneration
                ) {
                    val pendingTool = updatedConversation.currentMessages
                        .asReversed()
                        .asSequence()
                        .flatMap { it.parts.asReversed().asSequence() }
                        .filterIsInstance<UIMessagePart.Tool>()
                        .firstOrNull { it.isPending }
                    if (pendingTool != null) {
                        notifications.sendToolApprovalRequiredNotification(
                            conversationId = conversationId,
                            senderName = senderName,
                            pendingTool = pendingTool,
                        )
                    } else {
                        notifications.sendGenerationDoneNotification(conversationId, senderName)
                    }
                }
                // The sidebar's unread dot: a finished reply nobody is looking at is unread.
                if (completionCause == null && !waitsForAnswer && !updatedConversation.isEphemeral &&
                    !me.rerere.rikkahub.data.ai.tools.HeadlessConversations.isHeadless(conversationId)
                ) {
                    val read = isForeground.value && conversationId in conversationsOnScreen
                    appScope.launch(Dispatchers.IO) {
                        runCatching { conversationRepo.markReplyDone(conversationId, read) }
                            .onFailure { android.util.Log.w("ChatService", "unread mark failed", it) }
                    }
                }
            }.collect { chunk ->
                when (chunk) {
                    is GenerationChunk.Messages -> {
                        // Buffer the newest chunk; the full state merge
                        //  runs at most every
                        // STREAM_STATE_MIN_INTERVAL_MS instead of per chunk, which also
                        // paces the UI recomposition that follows it.
                        synchronized(streamApplyLock) { pendingStreamedMessages = chunk.messages }

                        // Persist immediately when a tool transitions to "execution
                        // started but no output yet" — this writes the executionStartedAt
                        // breadcrumb to disk so a process kill mid-execute leaves a clear
                        // signal for the next replay (see GenerationLoop.kt's replay
                        // safety pass: started + executionStartedAt + empty → Denied
                        // interrupted_unknown_outcome). The gate covers Auto
                        // tools too: they take the identical mark-then-execute path, and an
                        // Auto breadcrumb left to the 500 ms stream snapshot could be lost
                        // with the process, making replay re-run a side-effecting call.
                        val needsImmediatePersist = chunk.messages.lastOrNull()?.parts?.any { p ->
                            p is UIMessagePart.Tool &&
                                p.executionStartedAt != null &&
                                p.output.isEmpty()
                        } ?: false
                        if (streamCoalescer.shouldApply(force = needsImmediatePersist)) {
                            trailingFlush?.cancel()
                            applyStreamedMessages()
                        } else if (trailingFlush?.isActive != true) {
                            // Waits only until a full interval since the last apply has passed,
                            // and counts as an apply itself (one clock, no double apply after it).
                            val waitMs = streamCoalescer.trailingDelayMs()
                            trailingFlush = appScope.launch {
                                kotlinx.coroutines.delay(waitMs)
                                streamCoalescer.markApplied()
                                applyStreamedMessages()
                            }
                        }
                        // Only marks: the save (at most twice a second, the last state included
                        // after a pause) runs on the persistence writer, so this collector never
                        // waits on a Room transaction while text is arriving.
                        streamingPersistence.mark(conversationId)
                        if (needsImmediatePersist) {
                            streamingPersistence.persistNow(conversationId)
                            val started = chunk.messages.lastOrNull()?.getTools().orEmpty()
                                .filter { it.executionStartedAt != null && it.output.isEmpty() }
                                .map { "${it.toolCallId}@${it.executionStartedAt}" }
                            savedToolStarts.update { it + started }
                        }

                        // 如果应用不在前台，发送 Live Update 通知
                        // Coalesced: rebuilding + posting per streamed chunk fired ~20-100/s
                        // and Android dropped most of them; ~1.3/s keeps it live and cheap.
                        if (!isForeground.value && settings.displaySetting.enableNotificationOnMessageGeneration && settings.displaySetting.enableLiveUpdateNotification) {
                            if (notifications.liveUpdateDue(conversationId)) {
                                // This runs inside the generation
                                // collector. A notification failure (POST_NOTIFICATIONS revoked
                                // mid-turn, a RemoteServiceException on a malformed update, a
                                // dead channel) used to propagate out of the flow and kill the
                                // turn - the answer was lost because the progress bar could not
                                // be drawn.
                                // Rooms: ONE update for the room, from presence ("Rex, Juno
                                // answering", Stop). Members share the conversation's rate limit
                                // and tag, so it updates in place.
                                runCatching {
                                    if (roomTurn == null) notifications.sendLiveUpdateNotification(conversationId, chunk.messages, senderName)
                                    else notifications.sendRoomLiveUpdateNotification(conversationId, roomPresenceFlow(conversationId).value, roomMembers, roomNames, speakerAssistantId)
                                }.onFailure { Log.w(TAG, "live update notification failed", it) }
                            }
                        }
                    }
                }
            }
        }

        val generationFailure = generationResult.exceptionOrNull()
        // Deleted mid-reply: nothing below touches the gone chat (each read here opened a new,
        // empty session for it, which an Undo then merged the chat onto). The turn ends as a
        // stopped one, so its caller's after-turn work does not run for it either.
        if (deletedConversations.isDeleted(conversationId)) {
            throw (generationFailure as? CancellationException) ?: CancellationException("chat $conversationId was deleted")
        }
        // Rooms: the member's own last message, never a peer's.
        // A room's regenerate writes mid-chat: its reply, by id, not the round's last message.
        val lastMessage = getConversationFlow(conversationId).value.let { live ->
            when {
                roomTurn != null -> roomTurn.ownLast(live)
                messageRange != null && initialConversation.roomMode.isRoom ->
                    turnReplyId?.let { id -> live.currentMessages.firstOrNull { it.id == id } } ?: live.currentMessages.lastOrNull()
                else -> live.currentMessages.lastOrNull()
            }
        }
        // The messages present when this attempt began (a regenerate's old answer among them).
        val turnStartIds = initialConversation.currentMessages.mapTo(HashSet()) { it.id }
        // A regenerate in a 1:1 chat: true once its new version is written (the chat then ends at
        // that reply), false while the old answer still stands. Null outside a regenerate, in a
        // room (what follows a member's answer can stay in place there), or when neither holds.
        val regenerate = messageRange?.takeIf { !initialConversation.roomMode.isRoom }?.let { range ->
            regenerateLanded(getConversationFlow(conversationId).value, range, turnStartIds)
        }
        // Every retry below starts from this: the same turn with its resolved chain, deadline,
        // clock and sealed ids, and no second compaction for a too-long request. A regenerate whose
        // new version is written retries as an ordinary turn on that reply: from the range it
        // would write yet another version without the attempt's tool results and run them again.
        val carried = attempt.forRetries(effectiveFailoverChain, turnDeadline, clock, sealedForWake)
            .let { if (regenerate == true) it.withoutRange() else it }
            .let { base ->
                // The reply this turn already wrote sits among the retry's input; a Stop during the
                // retry must still mark it as cancelled.
                val own = lastMessage?.takeIf { reply ->
                    reply.role == MessageRole.ASSISTANT &&
                        (reply.id !in turnStartIds || regenerate == true || reply.id == attempt.ownReplyId || reply.id == continueReplyId)
                }?.id
                base.copy(ownReplyId = own)
            }
        // A tool round normally ends with an ASSISTANT message containing executed
        // tool calls. That message is still a valid point for a context-limit retry:
        // compact the conversation and retry after the tool results have been stored.
        val canRetryAfterContextLimit =
            lastMessage?.role != MessageRole.ASSISTANT ||
                lastMessage.getTools().any { it.isExecuted }
        // A regenerate that wrote nothing yet: the chat is summarised only up to the reply it
        // replaces (that reply must not be folded into the summary), and the retry keeps its range.
        val shrinkEnd = messageRange?.takeIf { regenerate == false }?.let { it.endInclusive + 1 }
        if (
            roomTurn == null &&
            allowContextRetry &&
            (messageRange == null || regenerate != null) &&
            settings.enableAutoCompaction &&
            generationFailure != null &&
            generationFailure.isContextLimitError() &&
            // A chat on the phone without a compression model off it gets no summary, so the same
            // request is not sent again.
            compactsChatOn(settings, model) &&
            // Nothing written by an untouched regenerate can be duplicated by its retry.
            (shrinkEnd != null || canRetryAfterContextLimit)
        ) {
            // Some providers omit context_length metadata or reject requests because their
            // system/tool schema overhead is larger than the local estimate. Force one
            // compaction pass and retry the same user turn once before surfacing the provider
            // error. The partial-output guard above prevents duplicating an already-streamed
            // assistant response.
            val session = getOrCreateSession(conversationId)
            val forcedView = runCatching {
                compactionController.prepareMessagesForGeneration(
                    conversation = getConversationFlow(conversationId).value,
                    settings = settings,
                    assistant = assistant,
                    model = model,
                    processingStatus = session.processingStatus,
                    force = true,
                    compactEntireContext = true,
                    endExclusive = shrinkEnd,
                )
            }.onFailure {
                Log.w(TAG, "Context-limit retry compaction failed", it)
            }.getOrNull()
            if (forcedView?.compaction != null) {
                forcedView.newlyCreatedAutoCompaction?.let { compaction ->
                    getConversationFlow(conversationId).value.currentMessages
                        .let { shown -> if (shrinkEnd != null) shown.take(shrinkEnd) else shown }
                        .lastOrNull { it.role == MessageRole.ASSISTANT }
                        ?.let { sourceMessage ->
                            compactionController.attachAutomaticCompactionPresentation(
                                conversationId = conversationId,
                                messageId = sourceMessage.id,
                                compaction = compaction,
                            )
                        }
                    // Memory SOTA program - durable facts from the fresh summary.
                    val distillHeadless = me.rerere.rikkahub.data.ai.tools.HeadlessConversations
                        .isHeadless(conversationId)
                    // Not from a chat someone else is in (their words).
                    if (!othersTurn) launchAuxJob(conversationId, AuxJobKind.COMPACTION_DISTILL) {
                        aux.distillMemoriesFromCompaction(
                            conversationId,
                            assistant,
                            compaction.summary,
                            headlessAtSchedule = distillHeadless,
                        )
                    }
                }
                // Everything rides along: the one-shot overrides, the member and its wake, a
                // Continue of the same reply, and the failover, reflection and resume state. An
                // untouched regenerate keeps its range and picks the new summary up from it.
                reenterReply(conversationId, carried.ownReplyId, carried)
                return
            }
        }

        // Wire-up round - cross-provider failover: when the attempt failed with a
        // failover-eligible error and the chain has a next model, retry the whole turn on
        // it. Runs AFTER the context-limit compaction retry (an in-place compaction is
        // preferred over switching models) and recurses at most chain-length times.
        // Only fail over when the failed attempt did not leave an
        // unfinished assistant tail: re-entering generation would merge the next model's
        // answer into the partial prefix (the context-limit retry above refuses the same
        // shape via canRetryAfterContextLimit).
        if (generationFailure != null && generationFailure !is CancellationException &&
            canFailoverFromTail(lastMessage, lastStepStart)
        ) {
            val reason = failoverReasonFor(generationFailure)
            val nextIndex = failoverIndex + 1
            val nextModelId = if (reason != null) effectiveFailoverChain.getOrNull(nextIndex) else null
            if (reason != null && nextModelId != null) {
                val nextName = settings.findModelById(nextModelId)?.let { next ->
                    next.displayName.ifBlank { next.modelId }
                } ?: nextModelId.toString()
                getOrCreateSession(conversationId).processingStatus.value =
                    context.getString(R.string.chat_page_failover_switched, nextName, reason)
                Logging.log(TAG, "failover ($reason): switching to $nextName (chain index $nextIndex)")
                // The same member, wake, range (until a regenerate's new version is written), step
                // limit, reflection state and resume count: a new model restarts none of them.
                reenterReply(conversationId, carried.ownReplyId, carried.onFallback(nextIndex))
                return
            }
        }

        // SOTA round C - reflection retry (plan->act->reflect, phase 1b). A turn that
        // force-ended on max_steps / loop_guard gets ONE fast-model reflection: guidance
        // re-runs the turn once with a bounded budget; give-up keeps the honest stop and
        // explains why on the message. turn_budget is excluded - the wall-clock cap is
        // already the budget.
        val forcedStopReason = lastMessage?.takeIf { it.role == MessageRole.ASSISTANT }?.stopReason
        if (
            roomTurn == null &&
            generationFailure == null &&
            lastMessage != null &&
            ReflectionPolicy.shouldReflect(
                stopReason = forcedStopReason,
                enabled = settings.enableReflectionRetry,
                depth = reflectionDepth,
            ) &&
            !me.rerere.rikkahub.data.ai.tools.HeadlessConversations.isHeadless(conversationId)
        ) {
            // The loop may have reflected already, to decide whether the stop gets its wrap-up.
            val outcome = reflectedDuringTurn
                ?: reflectOnMessages(conversationId, forcedStopReason.orEmpty(), getConversationFlow(conversationId).value.currentMessages)
            when (outcome) {
                is ReflectionPolicy.Outcome.Guidance -> {
                    attachReflectionAnnotation(
                        conversationId = conversationId,
                        messageId = lastMessage.id,
                        gaveUp = false,
                        note = outcome.note,
                    )
                    // Stays on the model that got this far, spends from the same budget and keeps
                    // the resume count.
                    reenterReply(conversationId, carried.ownReplyId, carried.afterReflection(outcome.note))
                    return
                }
                is ReflectionPolicy.Outcome.GiveUp -> attachReflectionAnnotation(
                    conversationId = conversationId,
                    messageId = lastMessage.id,
                    gaveUp = true,
                    note = outcome.reason,
                )
                ReflectionPolicy.Outcome.None -> Unit
            }
        }

        // Retry status is transient. Clear it before surfacing the final result so a failed
        // stream does not leave the conversation stuck on “retrying” after the error card appears.
        if (roomTurn != null) roomTurn.processingStatus.value = null
        else getOrCreateSession(conversationId).processingStatus.value = null

        // A connection that dropped after the reply started is picked up where it stopped.
        val dropped = generationResult.exceptionOrNull()
        if (roomTurn == null && dropped != null && dropped !is CancellationException) {
            // A reply an approval resume or a retry re-entered is this turn's too.
            val resumeId = replyToResume(dropped, getConversationFlow(conversationId).value, turnStartIds, resumeAttempt, continueReplyId ?: attempt.ownReplyId)
            if (resumeId != null) {
                Log.w(TAG, "handleMessageComplete: connection dropped; resuming reply $resumeId (try ${resumeAttempt + 1})", dropped)
                getOrCreateSession(conversationId).processingStatus.value =
                    context.getString(R.string.chat_resume_after_drop)
                // The resume stays on the model that dropped (not the chain's first) and keeps
                // the reflection state, so it cannot restart the failover or reflection budget.
                // What the reply already cost stays on it, a Stop during the resume included.
                reenterReply(conversationId, resumeId, carried.resumeReply(resumeId))
                return
            }
        }

        generationResult.onFailure {
            if (it is CancellationException) throw it
            if (roomTurn != null) {
                // One member failing does not pause the room or touch a peer's message.
                roomTurn.failure = it
                updateConversationState(conversationId) { current -> current.stampFailedById(roomTurn.ownLast(current)?.id) }
                streamingPersistence.mark(conversationId)
                streamingPersistence.persistNow(conversationId)
                // A too-long request the round will compact and retry: no error card for it now.
                val retryComing = roomTurn.overflowRetryPending &&
                    me.rerere.rikkahub.service.chat.overflowRetryable(it, roomTurn.ownMessages())
                if (!retryComing) {
                    addError(
                        it,
                        conversationId,
                        origin = ChatErrorOrigin.REPLY,
                        title = me.rerere.rikkahub.room.RoomText.memberName(
                            assistant.name,
                            context.getString(R.string.assistant_page_default_assistant),
                        ),
                    )
                }
                Logging.log(TAG, "room member turn failed: $it")
                return
            }
            val failureQueue = sessions[conversationId]?.messageQueue
            // Whether this failure is what paused the queue (the auto-continue below undoes only that).
            val pausedByThisFailure = failureQueue != null && !failureQueue.state.value.paused
            failureQueue?.pause()

            // 取消 Live Update 通知
            notifications.cancelLiveUpdateNotification(conversationId)

            // The reply this turn left half-written says it failed, with Continue and Retry.
            updateConversationState(conversationId) { current ->
                stampFailedReply(current, turnStartIds - setOfNotNull(continueReplyId, attempt.ownReplyId))
            }

            // Persist the in-memory snapshot so the Auto/Pending → Denied transitions
            // GenerationLoop did inside its try/catch (the "generation_failed" recovery
            // path) survive a process restart. Without this, the failure path only
            // updates memory and the persisted DB row keeps the stale Pending state
            // forever — replay would re-run the loop against unrecoverable shape.
            runCatching {
                saveLiveState(conversationId)
            }.onFailure { saveErr ->
                Log.w(TAG, "handleMessageComplete: failure-path save failed", saveErr)
            }

            // E5 - a connection that drops after the reply started used to leave it half-written
            // until the owner tapped Continue. Once per reply, a failure that a fresh request can
            // get past (network, stall, overload: not auth, quota, blocked or context-full) picks
            // the reply up where it stopped; a second drop shows the error and the chip as before.
            // It runs here, in this turn's job: Continue would start a new job and cancel this one,
            // ending the turn's ticket on the half reply and leaving the queue paused.
            val halfWritten = getConversationFlow(conversationId).value.currentMessages.lastOrNull()
            if (halfWritten != null && shouldAutoContinueAfterDrop(it, halfWritten, autoContinuedReplies)) {
                val mode = continueModeFor(halfWritten.stopReason, halfWritten)
                val prepared = mode?.let { prepareContinuation(getConversationFlow(conversationId).value, halfWritten.id) }
                if (mode != null && prepared != null) {
                    Logging.log(TAG, "handleMessageComplete: stream dropped mid-reply; continuing it once")
                    // Undo this failure's pause only: a queue paused before (Stop, an earlier
                    // failure) waits for his Resume. Messages kept from before the app closed are
                    // held by their mark, which a resume does not touch.
                    if (pausedByThisFailure) failureQueue.resume()
                    saveConversation(conversationId, prepared.conversation)
                    var finished = false
                    try {
                        handleMessageComplete(
                            conversationId,
                            carried.autoContinue(halfWritten.id, mode, longTaskDeadline(conversationId)),
                        )
                        finished = true
                    } finally {
                        restoreContinuedUsage(conversationId, halfWritten.id, prepared, finished)
                    }
                    return
                }
            }

            it.printStackTrace()
            val attemptedNames = failoverAttemptNames(effectiveFailoverChain, failoverIndex) { modelId ->
                settings.findModelById(modelId)?.let { m -> m.displayName.ifBlank { m.modelId } }
            }
            addError(
                it,
                conversationId,
                origin = ChatErrorOrigin.REPLY,
                title = if (attemptedNames != null) {
                    context.getString(R.string.error_title_generation_failover, attemptedNames)
                } else {
                    context.getString(R.string.error_title_generation)
                },
            )
            Logging.log(TAG, "handleMessageComplete: $it")
            Logging.log(TAG, it.stackTraceToString())
        }.onSuccess {
            if (roomTurn != null) {
                // Saved without replacing the live state (peers keep writing); title, extraction
                // and the rest run once for the whole round.
                streamingPersistence.mark(conversationId)
                streamingPersistence.persistNow(conversationId, updateSearchIndex = true)
                return
            }
            // E1 - a note that came in after the turn's last step was never read: it goes out as an
            // ordinary message, answered next.
            steerQueues.remove(conversationId)?.takeIf { it.isNotEmpty() }?.let { leftover ->
                Logging.log(TAG, "handleMessageComplete: ${leftover.size} mid-task note(s) arrived after the last step; sending")
                // His notes give YOLO back; one from the browser keeps the turn the browser's.
                val fromWeb = leftover.any { it.fromWeb }
                sendMessage(
                    conversationId,
                    listOf(UIMessagePart.Text(leftover.joinToString("\n\n") { it.text })),
                    ownerTyped = !fromWeb,
                    webTurn = fromWeb,
                )
                persistQueuedInput(conversationId)
            }
            val finalConversation = getConversationFlow(conversationId).value

            saveConversation(conversationId, finalConversation)

            // Read now: a sealed run's worker unseals before this job runs.
            val titleSealed = me.rerere.rikkahub.data.ai.tools.HeadlessConversations.isSealed(conversationId)
            launchAuxJob(conversationId, AuxJobKind.TITLE) {
                aux.generateTitle(conversationId, finalConversation, sealed = titleSealed)
            }

            // Post-turn extraction (gated; best-effort aux job so a slow extraction model
            // never delays the next user turn). Memories AND commitments
            // are extracted in ONE aux call when both gates are on (the two calls used to
            // send the same exchange to the same model twice); single-gate turns keep their
            // dedicated prompt inside extractAfterTurn (the commitment arm keeps its OWN
            // gate, decoupled from the memory toggles). The
            // headless flag is captured at SCHEDULE time: a headless worker unmarks the
            // conversation moments after generation clears, and reading the flag at run
            // time let headless sessions write their content into user memory.
            val extractionHeadless = me.rerere.rikkahub.data.ai.tools.HeadlessConversations
                .isHeadless(conversationId)
            // Someone else's words never become his memories, commitments or continuity, headless
            // mark or not (it lives in memory, so a restart drops it).
            if (!othersTurn) {
                launchAuxJob(conversationId, AuxJobKind.EXTRACTION) {
                    aux.extractAfterTurn(conversationId, assistant, headlessAtSchedule = extractionHeadless)
                }
            }

            // E6 - a reply that did things gets a second look (fast model, tools off); a claim the
            // actions do not back is set straight under it. Headless runs have nobody to read it.
            if (!extractionHeadless) {
                launchAuxJob(conversationId, AuxJobKind.TASK_CHECK) {
                    aux.checkTaskAnswer(conversationId)
                }
            }

            // F11 Companionship: record the interactive turn for the continuity block.
            // Headless runs (cron / sub-agent / external automation) must not grow the
            // relationship stats, so they are skipped outright.
            if (!me.rerere.rikkahub.data.ai.tools.HeadlessConversations.isHeadless(conversationId) && !othersTurn) {
                launchAuxJob(conversationId, AuxJobKind.COMPANION) {
                    runCatching {
                        companionPreferences.recordTurn(assistant.id.toString(), conversationId.toString())
                    }.onFailure { Log.w(TAG, "companion recordTurn failed", it) }
                }
            }

            // Ops round - token-budget alert (announced once per crossing; best effort). A re-entered
            // reply's earlier cost is set aside until reenterReply adds it back: it is counted here.
            val budgetView = attempt.ownReplyId
                ?.let { reply -> finalConversation.withContinuedUsage(reply, attempt.reenteredUsage) }
                ?: finalConversation
            maybeAnnounceBudgetAlert(conversationId, assistant, budgetView)
        }
    }

    /**
     * Token-budget alert: fires a notification when this conversation crosses its soft or
     * hard cap for the first time (once per crossing; re-arms after usage falls back under
     * the soft cap). Best-effort - a failure here must never disturb the turn.
     */
    private fun maybeAnnounceBudgetAlert(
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
    private suspend fun workspaceDownloadOn(workspaceId: Uuid?): Boolean = try {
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
    private suspend fun attachReflectionAnnotation(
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
    private suspend fun reflectOnMessages(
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

    private val mutations: ChatConversationMutationController by lazy { ChatConversationMutationController(mutationHost()) }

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
