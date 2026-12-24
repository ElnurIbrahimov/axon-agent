package me.rerere.rikkahub.service

// File-level helpers split out of ChatService (completion pipeline
// extraction, part 1: pure functions + timeout/compaction/failover/fork support).
// Same package as ChatService: no import changes anywhere.

import android.app.Application
import android.content.Context
import android.util.Log
import androidx.core.net.toUri
import kotlinx.coroutines.CancellationException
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
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.finishPendingTools
import me.rerere.ai.ui.finishReasoning
import me.rerere.ai.ui.isEmptyInputMessage
import me.rerere.common.android.Logging
import me.rerere.rikkahub.data.ai.isContextLimitError
import me.rerere.rikkahub.data.ai.isOnDevice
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
import me.rerere.rikkahub.utils.sendNotification
import me.rerere.rikkahub.R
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
import me.rerere.rikkahub.data.ai.tools.createWorkspaceTools
import me.rerere.rikkahub.data.ai.tools.shouldUseExternalWebSearch
import me.rerere.rikkahub.data.preferences.isWorkspaceToolName
import me.rerere.rikkahub.data.files.SkillManager
import me.rerere.rikkahub.data.ai.transformers.Base64ImageToLocalFileTransformer
import me.rerere.rikkahub.data.ai.transformers.DocumentAsPromptTransformer
import me.rerere.rikkahub.data.ai.transformers.OcrTransformer
import me.rerere.rikkahub.data.ai.transformers.PlaceholderTransformer
import me.rerere.rikkahub.data.ai.transformers.PromptInjectionTransformer
import me.rerere.rikkahub.data.ai.transformers.RegexOutputTransformer
import me.rerere.rikkahub.data.ai.transformers.ResearchDepthTransformer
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
import kotlinx.coroutines.async
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.plus
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationCompaction
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.AssistantAffectScope
import me.rerere.rikkahub.subagent.SubAgentRegistry
import me.rerere.rikkahub.data.model.localFileUrls
import me.rerere.rikkahub.data.model.replaceRegexes
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.data.model.updateRoomMessage
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.FolderRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.isTrivialRecallQuery
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.workspace.WorkspaceShellStatus
import java.time.Instant
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

/**
 * Per-tool re-run timeout for approval.rerunTool(). The old flat 60 s cap made
 * `deep_research` re-runs ALWAYS time out (the engine's own budget alone is minutes);
 * research gets its engine budget plus a synthesis margin, everything else keeps 60 s.
 */
private val RERUN_TOOL_TIMEOUT_MS: Map<String, Long> = mapOf(
    // Budget-aware: depth=deep overrides the engine budget to
    // DEEP_BUDGET_MS (12 min), which the old DEFAULT+margin entry (10 min) undershot - a
    // legal deep re-run could time out.
    "deep_research" to (me.rerere.rikkahub.data.ai.tools.DEEP_BUDGET_MS + 120_000L),
    // The digest is snippet-only and keeps the engine default.
    "research_digest" to (me.rerere.rikkahub.data.ai.research.DeepResearchEngine.DEFAULT_TOTAL_BUDGET_MS + 120_000L),
)
internal const val RERUN_DEFAULT_TIMEOUT_MS = 60_000L

internal fun rerunTimeoutMsFor(toolName: String): Long =
    RERUN_TOOL_TIMEOUT_MS[toolName] ?: RERUN_DEFAULT_TIMEOUT_MS

internal const val COMPACTION_REQUEST_TIMEOUT_MS = 3 * 60_000L
internal const val COMPACTION_TOTAL_TIMEOUT_MS = 8 * 60_000L
internal const val COMPACTION_MAX_REQUEST_OUTPUT_TOKENS = 16_384
internal const val MAX_PARALLEL_COMPACTION_REQUESTS = 4
internal const val MAX_FULL_CONTEXT_MAP_GROUPS = 8
/**
 * Cap the automatic-compaction raw tail at half of the trigger threshold (after reserving room
 * for the summary itself). Landing right at the trigger means the very next tool result crosses
 * it again, forcing a brand-new summary - a new request prefix and therefore a full cache miss -
 * on almost every turn. Leaving this much headroom lets several turns reuse the same cached
 * prefix before compaction has to fire again.
 */
internal const val COMPACTION_TAIL_BUDGET_PERCENT = 50
internal const val MIN_AUTOMATIC_TAIL_BUDGET_TOKENS = 512




/**
 * The request params of a background call (title, summary, planner, checks, memory work). Never
 * with the provider's own image generation: no background job makes an image, and in someone
 * else's turn it would spend his money.
 */
internal fun backgroundTextGenerationParams(
    model: Model,
    reasoningLevel: ReasoningLevel = ReasoningLevel.OFF,
): TextGenerationParams = TextGenerationParams(
    model = model.copy(tools = model.tools - me.rerere.ai.provider.BuiltInTools.ImageGeneration),
    reasoningLevel = reasoningLevel,
    customHeaders = model.customHeaders,
    customBody = model.customBodies,
)

/**
 * Resolve the compression model's usable context ceiling. The token-threshold setting is an
 * explicit user-controlled limit when that mode is selected, which also covers providers such
 * as Codex whose model list does not publish context metadata.
 */
internal fun compactionContextLength(settings: Settings, model: Model): Int? =
    settings.getCompactionContextLength(model)

/**
 * Resolve the model to compress against. `settings.compressModelId` defaults to (and is
 * user-selectable as) the "Auto" placeholder, a literal [Model] owned by the built-in
 * "RikkaHub" provider, which ships disabled — so resolving it as a real model and then
 * discovering its provider is disabled used to surface as an opaque failure. Falls through, in
 * order: the configured model (unless it's the Auto placeholder or its provider is disabled),
 * the current chat model (same guard), then the first model belonging to any enabled provider.
 * The two stand-ins are never a model on the phone: its engine holds the chat's prompt, and a
 * summary there would push it out. Returns null only when none of those is usable.
 */
internal fun resolveCompressionModel(settings: Settings): Model? {
    fun Model.takeIfUsable(): Model? {
        if (id == DEFAULT_AUTO_MODEL_ID) return null
        val provider = findProvider(settings.providers) ?: return null
        return if (provider.enabled) this else null
    }

    settings.findModelById(settings.compressModelId)?.takeIfUsable()?.let { return it }
    settings.getCurrentChatModel()?.takeIfUsable()?.takeUnless { it.isOnDevice(settings) }?.let { return it }
    return settings.providers
        .filter { it.enabled && !it.isOnDevice() }
        .flatMap { it.models }
        .firstNotNullOfOrNull { it.takeIfUsable() }
}

/**
 * Whether a chat on [chatModel] may be summarised. A chat on a model on the phone only with a
 * compression model he picked that is on and not on the phone: the provider trims that chat's
 * request itself, and a summary on the same engine would push the chat out of it.
 */
internal fun compactsChatOn(settings: Settings, chatModel: Model?): Boolean {
    if (chatModel == null || !chatModel.isOnDevice(settings)) return true
    val picked = settings.findModelById(settings.compressModelId)
        ?.takeIf { it.id != DEFAULT_AUTO_MODEL_ID }
        ?: return false
    val provider = picked.findProvider(settings.providers) ?: return false
    return provider.enabled && !provider.isOnDevice()
}

/**
 * Wire-up round - ordered failover chain for one turn: the primary model first, then the
 * assistant's fallback list filtered to entries that resolve to a model on an enabled
 * provider, deduped and capped at [MAX_FAILOVER_CHAIN]. [handleMessageComplete] walks this
 * list when a failover-eligible failure surfaces after the in-place retries were exhausted.
 */
internal fun buildFailoverChain(
    settings: Settings,
    assistant: me.rerere.rikkahub.data.model.Assistant,
    primaryModelId: Uuid?,
    /** Recent health of a fallback model; a failing one goes to the back (see [orderByHealth]). */
    health: (Uuid) -> me.rerere.rikkahub.data.ai.telemetry.ProviderHealthRow? = { null },
): List<Uuid> {
    val chain = mutableListOf<Uuid>()
    primaryModelId?.let { chain.add(it) }
    orderByHealth(assistant.fallbackModelIds, health).forEach { candidate ->
        if (chain.size >= MAX_FAILOVER_CHAIN) return@forEach
        if (candidate in chain) return@forEach
        val candidateModel = settings.findModelById(candidate) ?: return@forEach
        val provider = candidateModel.findProvider(settings.providers) ?: return@forEach
        if (!provider.enabled) return@forEach
        chain.add(candidate)
    }
    return chain
}

internal const val MAX_FAILOVER_CHAIN = 4

/** A fallback needs this many recent requests before its record counts. */
internal const val HEALTH_MIN_SAMPLES = 5

/** Below this share of good requests a fallback is treated as failing. */
internal const val HEALTH_MIN_SUCCESS = 0.5

/**
 * The owner's fallback order, except that a model failing lately (at least [HEALTH_MIN_SAMPLES]
 * recent requests, under [HEALTH_MIN_SUCCESS] of them good) moves to the back: a failover
 * should land on a model that works. Models without enough record keep their place.
 */
internal fun orderByHealth(
    candidates: List<Uuid>,
    health: (Uuid) -> me.rerere.rikkahub.data.ai.telemetry.ProviderHealthRow?,
): List<Uuid> {
    fun failing(id: Uuid): Boolean {
        val row = health(id) ?: return false
        return row.samples >= HEALTH_MIN_SAMPLES && row.successRate < HEALTH_MIN_SUCCESS
    }
    val (bad, good) = candidates.partition(::failing)
    return good + bad
}

/**
 * Resolve the model to embed memory text with. Mirrors [resolveCompressionModel]: the
 * configured id wins when it is a real model on an enabled provider; on Auto (or a stale
 * id) it falls through to the first EMBEDDING-type model of an enabled OpenAI-compatible
 * provider. Null = no embedding available - semantic recall falls back to keywords, writes
 * skip embedding (the memory page says so).
 */
internal fun resolveEmbeddingModel(settings: Settings): Model? {
    fun Model.usable(): Model? {
        if (id == DEFAULT_AUTO_MODEL_ID) return null
        val provider = findProvider(settings.providers) ?: return null
        if (!provider.enabled) return null
        // Embeddings are served by the OpenAI-compatible handler and by the Gemini API
        // (GoogleProvider.generateEmbedding; not on Vertex). A model typed EMBEDDING on any other
        // provider produced a caught exception on EVERY embed call: silent lexical fallback + log
        // noise, no explanation. Resolve to null instead so callers take their fallback path.
        val canEmbed = provider is me.rerere.ai.provider.ProviderSetting.OpenAI ||
            (provider is me.rerere.ai.provider.ProviderSetting.Google && !provider.vertexAI)
        if (!canEmbed) return null
        return this
    }

    settings.findModelById(settings.embeddingModelId)?.usable()?.let { return it }
    return settings.providers
        .filter { it.enabled }
        // Auto never picks a Gemini model by itself: memory text goes to Google only when the
        // owner chose that model.
        .filterIsInstance<me.rerere.ai.provider.ProviderSetting.OpenAI>()
        .flatMap { it.models }
        .firstOrNull { it.type == me.rerere.ai.provider.ModelType.EMBEDDING && it.usable() != null }
}

/** Message for the compression failure thrown when [resolveCompressionModel] finds nothing
 *  usable, naming the setting so the resulting error card is actionable. */
internal fun compressionModelUnavailableMessage(): String =
    "No enabled provider is available for compression. Set a different model under " +
        "\"Compress Model\" in Settings."

/**
 * Locates the [UIMessagePart.Tool] with [toolCallId] anywhere in [conversation]'s message
 * nodes, across every message version in each node (not just the currently-selected
 * branch) - the same scope [ChatService.handleToolApproval] mutates. Returns null if no
 * such part exists.
 */
internal fun findToolCallPart(conversation: Conversation, toolCallId: String): UIMessagePart.Tool? =
    conversation.messageNodes.asSequence()
        .flatMap { it.messages.asSequence() }
        .flatMap { it.parts.asSequence() }
        .filterIsInstance<UIMessagePart.Tool>()
        .firstOrNull { it.toolCallId == toolCallId }

/**
 * Returns [conversation] with the [UIMessagePart.Tool] matching [toolCallId] replaced by
 * [transform]'s result, wherever it appears (see [findToolCallPart]). Returns [conversation]
 * unchanged if no matching part exists.
 */
internal fun replaceToolCallPart(
    conversation: Conversation,
    toolCallId: String,
    transform: (UIMessagePart.Tool) -> UIMessagePart.Tool,
): Conversation {
    var found = false
    val updatedNodes = conversation.messageNodes.map { node ->
        node.copy(
            messages = node.messages.map { msg ->
                msg.copy(
                    parts = msg.parts.map { part ->
                        if (part is UIMessagePart.Tool && part.toolCallId == toolCallId) {
                            found = true
                            transform(part)
                        } else part
                    }
                )
            }
        )
    }
    return if (found) conversation.copy(messageNodes = updatedNodes) else conversation
}

/**
 * Result for a non-advancing automatic-compaction boundary (see
 * [ChatService.createAutomaticCompaction]): keep the existing compaction as a no-op rather
 * than aborting the turn, unless there is none to fall back to. Pure so the no-op-vs-throw
 * split is unit-testable without constructing a [ChatService].
 */
internal fun automaticCompactionNoOpResult(existingCompaction: ConversationCompaction?): ConversationCompaction =
    existingCompaction
        ?: throw IllegalStateException("No new messages available for automatic compaction")

/**
 * Records [compaction] via [onCreated] only when it is non-null, then returns it unchanged.
 * [ChatService.createAutomaticCompaction] returns null for a no-op boundary rather than the
 * pre-existing compaction (see its kdoc), specifically so its callers can tell a no-op apart
 * from a freshly created compaction when populating
 * [me.rerere.rikkahub.data.ai.CompactedMessageView.newlyCreatedAutoCompaction] -- recording a
 * no-op there would attach a "context compacted" tool card announcing a compaction that never
 * happened. Pure so the capture rule is unit-testable without constructing a [ChatService].
 */
internal fun recordAutoCompactionIfCreated(
    compaction: ConversationCompaction?,
    onCreated: (ConversationCompaction) -> Unit,
): ConversationCompaction? {
    compaction?.let(onCreated)
    return compaction
}

/** SOTA plan 4.3 - a fork's title carries its provenance (visible in History + header). */
internal const val FORK_TITLE_PREFIX = "Fork \u00b7 "

/** Title for a fork: the source title under a stable, checkable prefix. */
internal fun defaultForkTitle(sourceTitle: String): String =
    (FORK_TITLE_PREFIX + sourceTitle.trim().ifEmpty { "untitled" }).take(120)

/** True when a conversation title marks it as a branch (fork). */
internal fun isForkTitle(title: String): Boolean = title.startsWith(FORK_TITLE_PREFIX)

internal fun createForkConversation(
    source: Conversation,
    messageNodes: List<MessageNode>,
): Conversation = Conversation(
    id = Uuid.random(),
    assistantId = source.assistantId,
    title = defaultForkTitle(source.title),
    messageNodes = messageNodes,
    customSystemPrompt = source.customSystemPrompt,
    modeInjectionIds = source.modeInjectionIds,
    lorebookIds = source.lorebookIds,
    workspaceCwd = source.workspaceCwd,
    folderId = source.folderId,
)

data class ChatError(
    val id: Uuid = Uuid.random(),
    val title: String? = null,
    val error: Throwable,
    val conversationId: Uuid? = null,
    val timestamp: Long = System.currentTimeMillis(),
    val solution: ChatErrorSolution? = null,
    /** What went wrong, for the card's plain sentence and buttons. */
    val kind: ChatErrorKind = ChatErrorKind.OTHER,
    /** What failed: Retry and Switch model only make sense for a reply. */
    val origin: ChatErrorOrigin = ChatErrorOrigin.ACTION,
)

/** Where an error came from: a reply, something the user did, or a notice. */
enum class ChatErrorOrigin { REPLY, ACTION, WARNING }

/** The kinds of failure the error card explains in plain words. */
enum class ChatErrorKind { AUTH, PAYMENT, RATE_LIMIT, SERVER, TIMEOUT, CONTEXT_LIMIT, NETWORK, BLOCKED, OTHER }

/** Which [ChatErrorKind] a failure is, from its HTTP status, its type and its cause chain. */
internal fun classifyChatError(error: Throwable): ChatErrorKind {
    val causes = generateSequence(error) { it.cause }.take(8).toList()
    if (causes.any {
            it is me.rerere.ai.provider.stream.PromptBlockedException ||
                it is me.rerere.ai.provider.stream.ContentBlockedException
        }
    ) return ChatErrorKind.BLOCKED
    if (error.isContextLimitError()) return ChatErrorKind.CONTEXT_LIMIT
    val status = me.rerere.rikkahub.data.ai.statusCodeOf(error)
        ?: causes.filterIsInstance<me.rerere.ai.provider.providers.openai.ResponseStreamErrorException>().firstOrNull()?.statusCode
    when (status) {
        401, 403 -> return ChatErrorKind.AUTH
        402 -> return ChatErrorKind.PAYMENT
        429 -> return ChatErrorKind.RATE_LIMIT
        408 -> return ChatErrorKind.TIMEOUT
        in 500..599 -> return ChatErrorKind.SERVER
    }
    val inactivity = causes.any { it.message?.contains(me.rerere.rikkahub.data.ai.STREAM_INACTIVITY_TIMEOUT_MESSAGE) == true }
    if (inactivity || causes.any { it is java.net.SocketTimeoutException }) return ChatErrorKind.TIMEOUT
    if (causes.any { it is java.io.IOException }) return ChatErrorKind.NETWORK
    return ChatErrorKind.OTHER
}

enum class ChatErrorSolution {
    CheckFastModelSettings,
}

/**
 * Which errors belong to the OPEN conversation: its own plus app-level
 * errors that carry no conversation (background noise). Used by ChatVM's error surface so
 * a failed turn in another chat cannot pop cards into this one.
 */
fun visibleErrorsFor(errors: List<ChatError>, conversationId: Uuid): List<ChatError> =
    errors.filter { it.conversationId == null || it.conversationId == conversationId }

internal val inputTransformers by lazy {
    listOf(
        TimeReminderTransformer,
        PromptInjectionTransformer,
        PlaceholderTransformer,
        DocumentAsPromptTransformer,
        OcrTransformer,
        ResearchDepthTransformer,
    )
}

/**
 * [inputTransformers] for a turn someone other than the owner started (McpUrlGuard.isOthersTurn): a
 * photo never goes to his OCR model, and the placeholders that describe his phone read empty.
 */
internal val othersInputTransformers by lazy {
    inputTransformers.map { transformer ->
        when (transformer) {
            OcrTransformer -> me.rerere.rikkahub.data.ai.transformers.OthersOcrTransformer
            PlaceholderTransformer -> me.rerere.rikkahub.data.ai.transformers.OthersPlaceholderTransformer
            else -> transformer
        }
    }
}

/**
 * [conversation] with this turn's reply marked failed, so Continue and Retry show. Only a reply
 * this turn wrote (not among [idsBeforeTurn]) and not already marked is touched.
 */
internal fun stampFailedReply(conversation: Conversation, idsBeforeTurn: Set<kotlin.uuid.Uuid>): Conversation {
    val last = conversation.messageNodes.lastOrNull() ?: return conversation
    val reply = last.currentMessage
    if (reply.role != MessageRole.ASSISTANT || reply.id in idsBeforeTurn || reply.stopReason != null) return conversation
    val marked = last.copy(messages = last.messages.map { if (it.id == reply.id) it.copy(stopReason = "failed") else it })
    return conversation.copy(messageNodes = conversation.messageNodes.dropLast(1) + marked)
}

/** A reply made ready to be written into again, and the usage and steps of what it already wrote. */
internal data class Continuation(
    val conversation: Conversation,
    val priorUsage: me.rerere.ai.core.TokenUsage?,
    val priorSteps: List<me.rerere.ai.ui.StepUsage> = emptyList(),
)

/** How Continue picks up a stopped reply. */
internal enum class ContinueMode {
    /** Write the rest of the cut-off text into the same text. */
    TEXT,

    /** Carry on with the task after its last step, writing new parts. */
    TASK,
}

/**
 * One attempt at a turn: what [ChatService.handleMessageComplete] runs with. A first entry sets
 * only what it needs. Every retry of the same turn (the context-limit retry, a failover, the
 * reflection retry, the resume after a dropped connection, the auto-continue after a failed
 * stream) starts from [forRetries] and changes only what that retry changes, so state one retry
 * keeps cannot be reset by another that forgot to pass it on.
 */
internal data class TurnAttempt(
    /** A regenerate: the messages the new version is written from (null = the whole chat). */
    val messageRange: ClosedRange<Int>? = null,
    /** False once the turn has compacted for a too-long request: it never does so twice. */
    val allowContextRetry: Boolean = true,
    /** The models to fail over through, built on the first entry; [failoverIndex] walks it. */
    val failoverChain: List<Uuid> = emptyList(),
    val failoverIndex: Int = 0,
    /** 0 = the first attempt; the one reflection retry runs at 1 and never reflects again. */
    val reflectionDepth: Int = 0,
    val reflectionNote: String? = null,
    /** A step limit for this turn only (the reflection retry's short second try). */
    val maxStepsOverride: Int? = null,
    /** A model for this turn only (a regenerate with another model). */
    val modelOverrideId: Uuid? = null,
    /** The whole turn's wall-clock deadline: every retry spends from the first attempt's. */
    val turnDeadlineMs: Long? = null,
    /** The same turn's clock, with what a recording gave back. */
    val turnClock: me.rerere.rikkahub.data.ai.TurnClock? = null,
    /**
     * The room member taking this turn. Null = a 1:1 turn on the conversation's own assistant;
     * a member id makes the model, tools, memories, sender name and the speaker tag its own.
     */
    val speakerAssistantId: Uuid? = null,
    /** The room round's wake this turn serves: why the member was woken, and whether it closes. */
    val roomWake: me.rerere.rikkahub.room.RoomWake? = null,
    /** Continue: the stopped reply this turn writes the rest of. */
    val continueReplyId: Uuid? = null,
    /** How: the rest of its text, or the rest of its task (see continueModeFor). */
    val continueMode: ContinueMode = ContinueMode.TEXT,
    /** Times this turn already picked its reply up after a dropped connection. */
    val resumeAttempt: Int = 0,
    /** A retry: the reply this turn already wrote, which a Stop must still mark as cancelled. */
    val ownReplyId: Uuid? = null,
    /**
     * The usage set aside from [ownReplyId] when this attempt re-entered it (TurnRunner.reenterReply):
     * until this run's first request reports its own, it is the provider's last word on the prompt.
     */
    val reenteredUsage: me.rerere.ai.core.TokenUsage? = null,
    /** Rooms: the messages present when the wake started; no retry of it writes into them. */
    val roomSealedIds: Set<Uuid>? = null,
    /** Rooms (everyone at once): this member's turn among others writing at the same time. */
    val roomTurn: me.rerere.rikkahub.room.RoomMemberTurn? = null,
) {
    /**
     * What every retry starts from: the same turn, with the chain, deadline, clock and sealed ids
     * the first attempt resolved, and no second compaction for a too-long request.
     */
    fun forRetries(
        failoverChain: List<Uuid>,
        turnDeadlineMs: Long,
        turnClock: me.rerere.rikkahub.data.ai.TurnClock,
        roomSealedIds: Set<Uuid>?,
    ) = copy(
        allowContextRetry = false,
        failoverChain = failoverChain,
        turnDeadlineMs = turnDeadlineMs,
        turnClock = turnClock,
        roomSealedIds = roomSealedIds,
    )

    /** An ordinary turn on what the chat now ends with (a regenerate whose new version is written). */
    fun withoutRange() = copy(messageRange = null)

    /**
     * The failover to chain link [nextIndex]. It only follows a step that wrote no text, so it
     * carries on from that tail as a normal turn, never as a Continue of the reply's text.
     */
    fun onFallback(nextIndex: Int) = copy(
        failoverIndex = nextIndex,
        continueReplyId = null,
        continueMode = ContinueMode.TEXT,
    )

    /** The one reflection retry: [note] steers it, with a short step limit of its own. */
    fun afterReflection(note: String) = copy(
        reflectionDepth = reflectionDepth + 1,
        reflectionNote = note,
        maxStepsOverride = ReflectionPolicy.REFLECTION_MAX_EXTRA_STEPS,
        continueReplyId = null,
        continueMode = ContinueMode.TEXT,
    )

    /** Picks reply [replyId] up after its connection dropped, on the same model. */
    fun resumeReply(replyId: Uuid) = copy(
        messageRange = null,
        continueReplyId = replyId,
        continueMode = ContinueMode.TEXT,
        resumeAttempt = resumeAttempt + 1,
    )

    /**
     * Asks again after the connection dropped while a tool call was being written: an ordinary turn
     * on the reply, whose cut call is answered "it never ran", so the model writes it again. A turn
     * that was a Continue stays one: its first step only answers the call, so no text is asked for
     * twice, and its loop guard goes on leaving out the rounds before it.
     */
    fun afterCutCall() = copy(messageRange = null, resumeAttempt = resumeAttempt + 1)

    /**
     * Continues reply [replyId], half written when its stream failed, in [mode]. It gets a fresh
     * time budget ([turnDeadlineMs]: a long task's, or null for a new one) and, in a room, no
     * wake or sealed ids: the member finishes its own reply without a new cue.
     */
    fun autoContinue(replyId: Uuid, mode: ContinueMode, turnDeadlineMs: Long?) = copy(
        messageRange = null,
        turnDeadlineMs = turnDeadlineMs,
        turnClock = null,
        roomWake = null,
        roomSealedIds = null,
        continueReplyId = replyId,
        continueMode = mode,
        resumeAttempt = resumeAttempt + 1,
    )
}

/**
 * Where a regenerate over [range] stands once its attempt ended. True: its new version is written
 * and the chat ends at it (what followed stays with the old version). False: the old answer still
 * stands right after the range, so nothing was written. Null: neither (the chat changed under the
 * turn, or the new version did not become the end of the chat).
 */
internal fun regenerateLanded(conversation: Conversation, range: ClosedRange<Int>, idsBeforeTurn: Set<Uuid>): Boolean? {
    val at = range.endInclusive + 1
    val shown = conversation.messageNodes.getOrNull(at)?.currentMessage ?: return null
    if (shown.id in idsBeforeTurn) return false
    return if (conversation.messageNodes.size == at + 1) true else null
}

/**
 * The Continue that fits why [reply] stopped, or null when Continue cannot help (the token cap
 * or a safety filter; Retry is the way there). A reply cut off mid-text continues its text; a
 * task the app stopped between steps carries on with the task.
 */
internal fun continueModeFor(stopReason: String?, reply: me.rerere.ai.ui.UIMessage): ContinueMode? {
    // A call without a result cannot be continued from (prepareContinuation refuses it).
    if (reply.parts.any { it is me.rerere.ai.ui.UIMessagePart.Tool && !it.isExecuted }) return null
    val last = reply.parts.lastOrNull { it !is me.rerere.ai.ui.UIMessagePart.Reasoning }
    val endsInText = last is me.rerere.ai.ui.UIMessagePart.Text && last.text.isNotBlank()
    return when (stopReason) {
        null, "token_budget", "filtered" -> null
        "truncated", "context_full" -> ContinueMode.TEXT
        // The time limit can cut the answer itself mid-stream (no finish reason then); a
        // finished wrap-up or a tool round carries on with the task.
        "turn_budget" -> if (endsInText && reply.finishReason == null) ContinueMode.TEXT else ContinueMode.TASK
        "max_steps", "loop_guard", "tool_errors" -> ContinueMode.TASK
        else -> if (endsInText) ContinueMode.TEXT else ContinueMode.TASK
    }
}

/**
 * A reply about to be written into again: its stop mark goes, and its usage and steps are set
 * aside so the next run's own totals do not replace them (added back by [withContinuedUsage]).
 */
private fun me.rerere.ai.ui.UIMessage.readyToWriteAgain() = copy(stopReason = null, usage = null, stepUsages = emptyList())

/**
 * Readies reply [messageId] to be continued: it must be the chat's last message with no tool
 * call waiting (see [readyToWriteAgain]).
 */
internal fun prepareContinuation(conversation: Conversation, messageId: kotlin.uuid.Uuid): Continuation? {
    val last = conversation.messageNodes.lastOrNull() ?: return null
    val reply = last.currentMessage
    if (reply.id != messageId || reply.role != MessageRole.ASSISTANT) return null
    if (reply.parts.any { it is me.rerere.ai.ui.UIMessagePart.Tool && !it.isExecuted }) return null
    val ready = last.copy(messages = last.messages.map { if (it.id == messageId) it.readyToWriteAgain() else it })
    return Continuation(conversation.copy(messageNodes = conversation.messageNodes.dropLast(1) + ready), reply.usage, reply.stepUsages)
}

/**
 * Readies reply [replyId] for a re-entry of the turn that wrote it (TurnRunner.reenterReply): an
 * approval resume or a retry. Unlike [prepareContinuation] it may still hold a call waiting to
 * run. Null when the chat does not show it as an assistant reply.
 */
internal fun prepareReentry(conversation: Conversation, replyId: kotlin.uuid.Uuid): Continuation? {
    val reply = conversation.currentMessages.firstOrNull { it.id == replyId } ?: return null
    if (reply.role != MessageRole.ASSISTANT) return null
    return Continuation(
        conversation.updateRoomMessage(replyId) { it.readyToWriteAgain() },
        reply.usage,
        reply.stepUsages,
    )
}

/** Reply [messageId] with [prior] usage added to what the continuation spent, and [priorSteps] before its steps. */
internal fun Conversation.withContinuedUsage(
    messageId: kotlin.uuid.Uuid,
    prior: me.rerere.ai.core.TokenUsage?,
    priorSteps: List<me.rerere.ai.ui.StepUsage> = emptyList(),
): Conversation {
    if (prior == null && priorSteps.isEmpty()) return this
    return copy(
        messageNodes = messageNodes.map { node ->
            if (node.messages.none { it.id == messageId }) {
                node
            } else {
                node.copy(messages = node.messages.map { message ->
                    if (message.id != messageId) {
                        message
                    } else {
                        message.copy(
                            usage = if (prior == null) message.usage else message.usage?.let { prior + it } ?: prior,
                            stepUsages = priorSteps + message.stepUsages,
                        )
                    }
                })
            }
        },
    )
}

/** Times one turn picks up a reply after its connection dropped before giving up. */
internal const val MAX_RESUMES_AFTER_DROP = 2

/**
 * A dropped or stalled connection: worth picking up from where the reply stopped. A refusal
 * from the provider (an HTTP error, a stream error event, a block, a full context) is not.
 */
internal fun isDroppedConnection(failure: Throwable): Boolean {
    val causes = generateSequence(failure) { it.cause }.take(8).toList()
    if (causes.any {
            it is me.rerere.ai.util.HttpException ||
                it is me.rerere.ai.provider.providers.openai.ResponseStreamErrorException ||
                it is me.rerere.ai.provider.stream.PromptBlockedException ||
                it is me.rerere.ai.provider.stream.ContentBlockedException
        }
    ) return false
    if (failure.isContextLimitError()) return false
    return causes.any { it is java.io.IOException }
}

/**
 * Whether this reply stopped while tool calls were being written: the failed request left them, none
 * of them ran, and no other call waits. The turn can ask again (see [TurnAttempt.afterCutCall]).
 */
internal fun me.rerere.ai.ui.UIMessage.endsInCutCalls(): Boolean {
    val waiting = getTools().filter { !it.isExecuted }
    // Started and still without a result: it may have run, so nobody may say it did not.
    return waiting.isNotEmpty() && waiting.all { it.executionStartedAt == null } && waiting.all {
        (it.approvalState as? me.rerere.ai.ui.ToolApprovalState.Denied)?.source == me.rerere.ai.ui.DenialSource.GENERATION_FAILED
    }
}

/**
 * The reply to pick up after [failure], or null: the connection dropped, the reply this turn
 * wrote (or the one it is [continuing]) has text and no tool call waiting, and the turn has
 * resumed fewer than [MAX_RESUMES_AFTER_DROP] times. A reply that [endsInCutCalls] is picked up
 * after any failure a fresh request can get past: nothing of the cut step is kept.
 */
internal fun replyToResume(
    failure: Throwable,
    conversation: Conversation,
    idsBeforeTurn: Set<kotlin.uuid.Uuid>,
    attempt: Int,
    continuing: kotlin.uuid.Uuid?,
): kotlin.uuid.Uuid? {
    if (attempt >= MAX_RESUMES_AFTER_DROP) return null
    val reply = conversation.messageNodes.lastOrNull()?.currentMessage ?: return null
    if (reply.role != MessageRole.ASSISTANT) return null
    if (reply.id in idsBeforeTurn && reply.id != continuing) return null
    if (reply.endsInCutCalls()) return reply.id.takeIf {
        me.rerere.rikkahub.data.ai.shouldRetryGenerationStreamFailure(failure, retryAttempt = 0L, maxRetries = 1, receivedMeaningfulOutput = false)
    }
    if (!isDroppedConnection(failure)) return null
    if (reply.toText().isBlank()) return null
    if (reply.parts.any { it is me.rerere.ai.ui.UIMessagePart.Tool && !it.isExecuted }) return null
    return reply.id
}

/**
 * Whether a send resumes the message queue. A message the user sends resumes a queue paused by
 * Stop or a failure (it was swallowed before); a run the app drives, and a helper's result
 * ([workerResult]), resume only an empty one: a result must never send what his Stop held.
 * Messages kept from before the app closed are not counted in [queueEmpty]: they are held by their
 * mark until his Resume, so a send from any surface goes out and is answered.
 */
internal fun shouldResumeQueueOnSend(queueEmpty: Boolean, appOrigin: String?, workerResult: Boolean = false): Boolean =
    queueEmpty || (appOrigin == null && !workerResult)

/** Runs [a] and [b] at the same time and returns both results. */
internal suspend fun <A, B> inParallel(a: suspend () -> A, b: suspend () -> B): Pair<A, B> =
    kotlinx.coroutines.coroutineScope {
        val second = async { b() }
        a() to second.await()
    }

/**
 * E5 - whether a reply that failed mid-stream is picked up again on its own: it is an assistant
 * reply that already holds some text, the failure is one a fresh request can get past, it can be
 * continued, and it has not been continued this way before ([tried] records it).
 */
internal fun shouldAutoContinueAfterDrop(
    failure: Throwable,
    reply: me.rerere.ai.ui.UIMessage,
    tried: MutableSet<kotlin.uuid.Uuid>,
): Boolean {
    if (reply.role != me.rerere.ai.core.MessageRole.ASSISTANT) return false
    if (reply.parts.none { it is me.rerere.ai.ui.UIMessagePart.Text && it.text.isNotBlank() }) return false
    if (!me.rerere.rikkahub.data.ai.shouldRetryGenerationStreamFailure(failure, retryAttempt = 0L, maxRetries = 1, receivedMeaningfulOutput = false)) {
        return false
    }
    if (continueModeFor(reply.stopReason, reply) == null) return false
    return tried.add(reply.id)
}
