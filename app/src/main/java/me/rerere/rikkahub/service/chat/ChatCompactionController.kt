package me.rerere.rikkahub.service.chat

import me.rerere.rikkahub.data.usage.generateBackgroundText
import android.util.Log
import kotlin.uuid.Uuid
import kotlinx.coroutines.Dispatchers
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.service.COMPACTION_REQUEST_TIMEOUT_MS
import me.rerere.rikkahub.service.COMPACTION_TOTAL_TIMEOUT_MS
import me.rerere.rikkahub.service.COMPACTION_MAX_REQUEST_OUTPUT_TOKENS
import me.rerere.rikkahub.service.MAX_PARALLEL_COMPACTION_REQUESTS
import me.rerere.rikkahub.service.MAX_FULL_CONTEXT_MAP_GROUPS
import me.rerere.rikkahub.service.COMPACTION_TAIL_BUDGET_PERCENT
import me.rerere.rikkahub.service.MIN_AUTOMATIC_TAIL_BUDGET_TOKENS
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.automaticCompactionNoOpResult
import me.rerere.rikkahub.service.backgroundTextGenerationParams
import me.rerere.rikkahub.service.compactionContextLength
import me.rerere.rikkahub.service.compressionModelUnavailableMessage
import me.rerere.rikkahub.service.fromLastDailyBrief
import me.rerere.rikkahub.service.isDailyBriefTurn
import me.rerere.rikkahub.service.recordAutoCompactionIfCreated
import me.rerere.rikkahub.service.compactionModelFor
import me.rerere.rikkahub.service.compactsChatOn
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.ContextBudgetPlanner
import me.rerere.rikkahub.data.ai.ContextCompactionPlanner
import me.rerere.rikkahub.data.ai.ContextCompactionPresentation
import me.rerere.rikkahub.data.ai.CompactedMessageView
import me.rerere.rikkahub.data.ai.ContextCompactionView
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.AutoCompactionThresholdMode
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.datastore.getContextCompactionTargetTokens
import me.rerere.rikkahub.data.ai.metadata.resolveContextLength
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.ConversationCompaction
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.utils.applyPlaceholders
import java.time.Instant
import java.util.Locale
import kotlinx.datetime.toInstant

/** Same tag value as the pre-split code so logcat continuity is kept. */
private const val TAG = "ChatService"

/**
 * I8.5 - context compaction extracted from ChatService (prepare, automatic trigger,
 * summary generation, compress APIs). The service reaches this controller through
 * `by lazy` construction; prepareMessagesForGeneration / clearCompactionIfPrefixChanged
 * / compressConversation / compressConversationAsync stay as delegates.
 */
/**
 * A compaction timeout must surface as a normal failure. A bare
 * TimeoutCancellationException IS a CancellationException, so it was rethrown through the
 * turn's failure path (ChatService rethrows CEs), and the turn died with no error card,
 * no stop marker and a paused queue - indistinguishable from the user pressing Stop.
 */
internal class CompactionTimeoutException(message: String, cause: Throwable? = null) :
    IllegalStateException(message, cause)

/**
 * Runs [block] under [timeoutMs] and converts a timeout into [CompactionTimeoutException]
 * so it cannot be mistaken for user cancellation. Genuine upstream cancellation still
 * propagates - only TimeoutCancellationException is converted.
 */
internal suspend fun <T> withCompactionTimeout(
    timeoutMs: Long,
    label: String,
    block: suspend () -> T,
): T = try {
    withTimeout(timeoutMs) { block() }
} catch (e: TimeoutCancellationException) {
    throw CompactionTimeoutException("compaction $label timed out after ${timeoutMs}ms", e)
}

/** The newest calls of a reply still being written that a mid-turn compaction always keeps raw. */
internal const val MIN_RAW_CALLS_IN_FLIGHT = 5

internal class ChatCompactionController(private val service: ChatService) {
    // ---- 压缩对话历史 ----

    internal suspend fun prepareMessagesForGeneration(
        conversation: Conversation,
        settings: Settings,
        assistant: Assistant,
        model: Model,
        processingStatus: MutableStateFlow<String?>,
        force: Boolean = false,
        compactEntireContext: Boolean = false,
        /** A fresh turn or a room wave: compact first when its request would already be over the trigger. */
        atTurnStart: Boolean = false,
        /**
         * A regenerate that has written nothing yet: only the nodes before this index are read and
         * summarised, so the reply it replaces (and what follows) stays out of the summary.
         */
        endExclusive: Int? = null,
        /**
         * A compaction in the middle of a turn: the reply still being written. Neither it nor the
         * message it answers is summarised (only the reply's older steps can be left out of the
         * request, see foldInFlightReply), and [conversation] is the loop's own copy of the turn,
         * read instead of the live chat (which can still lack the step that just ran).
         */
        midTurnReplyId: Uuid? = null,
    ): CompactedMessageView {
        fun clipped(whole: Conversation): Conversation =
            if (endExclusive == null) whole else whole.copy(messageNodes = whole.messageNodes.take(endExclusive))
        fun current(): Conversation = clipped(if (midTurnReplyId != null) conversation else service.getConversationFlow(conversation.id).value)
        var view = loadCompactedMessageView(clipped(conversation))
        if (!settings.enableAutoCompaction) {
            return if (view.compaction?.isAuto == true) {
                ContextCompactionView.build(clipped(conversation), null)
            } else {
                view
            }
        }

        // Automatic compaction is driven by provider-reported usage: after a tool result, by an
        // actual context-limit error, or at the start of a turn whose last measured request plus
        // what came after it is already over the trigger. Never by a blind estimate of the
        // whole history.
        if (!force && !(atTurnStart && overCompactionTriggerAtTurnStart(
                messages = view.messages,
                triggerTokens = automaticCompactionTriggerTokens(settings, model),
                compactedAtMs = view.compaction?.createdAt?.toEpochMilli(),
            ))
        ) return view
        // A chat on the phone is summarised only by a compression model he picked off the phone;
        // without one its provider trims the request itself.
        if (!compactsChatOn(settings, model)) return view

        Log.i(
            TAG,
            "Auto compaction starting for ${conversation.id}: " +
                "provider usage reached the configured threshold or context limit, " +
                "modelContext=${model.contextLength}",
        )
        processingStatus.value = service.context.getString(R.string.chat_page_compressing)
        try {
            var newlyCreatedAutoCompaction: ConversationCompaction? = null
            val compaction = service.compactionMutexFor(conversation.id).withLock {
                val latestConversation = current()
                view = loadCompactedMessageView(latestConversation)
                val inFlightIndex = midTurnReplyId
                    ?.let { id -> latestConversation.currentMessages.indexOfFirst { it.id == id } }
                    ?.takeIf { it >= 0 }
                // A previous compaction may already cover every raw message. This can
                // happen when the provider reports another boundary before a new message
                // is appended. There is no further source material to summarize, so keep
                // the existing summary and continue with the compacted request view.
                if (
                    view.compaction != null &&
                    view.rawTailStartIndex >= latestConversation.messageNodes.size
                ) {
                    Log.i(TAG, "Auto compaction skipped: no new raw messages after existing summary")
                    view.compaction
                } else {
                    val targetTokens = settings.getContextCompactionTargetTokens(
                        compactionContextLength(settings, model),
                    )
                    val triggerTokens = automaticCompactionTriggerTokens(settings, model)
                    // Choose the tail boundary so the post-compaction request already lands
                    // comfortably below the trigger, instead of accepting a tail that sits right
                    // at it and re-summarizing on the next turn (see COMPACTION_TAIL_BUDGET_PERCENT).
                    val maxTailTokens = triggerTokens?.let {
                        (it * COMPACTION_TAIL_BUDGET_PERCENT / 100 - targetTokens)
                            .coerceAtLeast(MIN_AUTOMATIC_TAIL_BUDGET_TOKENS)
                    }
                    val firstCompaction = recordAutoCompactionIfCreated(
                        createAutomaticCompaction(
                            conversation = latestConversation,
                            currentView = view,
                            settings = settings,
                            targetTokens = targetTokens,
                            // A provider-reported context overflow means the local estimate
                            // missed provider overhead (often a very large tool result or
                            // schema). Drop the raw tail for this recovery pass so the
                            // continuation cannot immediately submit the same oversized request
                            // again. The deterministic tool ledger and the prose summary
                            // preserve the completed execution history, while the original
                            // messages remain stored in the conversation.
                            keepRecentToolCalls = if (compactEntireContext) {
                                0
                            } else {
                                settings.autoCompactionKeepRecentToolCalls
                            },
                            maxTailTokens = maxTailTokens,
                            inFlightIndex = inFlightIndex,
                        ),
                    ) { newlyCreatedAutoCompaction = it }
                    val firstView = firstCompaction?.let {
                        ContextCompactionView.build(latestConversation, it)
                    } ?: view
                    if (
                        triggerTokens != null &&
                        firstView.rawTailStartIndex < latestConversation.messageNodes.size &&
                        // As sent: the Daily brief's old raw days are not in its request.
                        ContextBudgetPlanner.estimateContextTokens(firstView.messages.fromLastDailyBrief()) >= triggerTokens
                    ) {
                        Log.i(
                            TAG,
                            "Automatic compaction tail still exceeds threshold; compacting the full active context",
                        )
                        recordAutoCompactionIfCreated(
                            createAutomaticCompaction(
                                conversation = latestConversation,
                                currentView = firstView,
                                settings = settings,
                                targetTokens = targetTokens,
                                keepRecentToolCalls = 0,
                                inFlightIndex = inFlightIndex,
                            ),
                        ) { newlyCreatedAutoCompaction = it } ?: firstView.compaction
                    } else {
                        firstCompaction ?: view.compaction
                    }
                }
            }
            val latestConversation = current()
            val built = ContextCompactionView.build(latestConversation, compaction).copy(
                newlyCreatedAutoCompaction = newlyCreatedAutoCompaction,
            )
            // Mid-turn and still over the trigger with nothing left before the request: the
            // reply's own older steps are folded, its newest calls kept raw (see foldInFlightReply).
            val trigger = automaticCompactionTriggerTokens(settings, model)
            if (midTurnReplyId == null || trigger == null) return built
            return ContextCompactionView.foldInFlightReply(
                view = built,
                replyId = midTurnReplyId,
                keepToolParts = settings.autoCompactionKeepRecentToolCalls.coerceAtLeast(MIN_RAW_CALLS_IN_FLIGHT),
                triggerTokens = trigger,
                noteTokens = settings.getContextCompactionTargetTokens(compactionContextLength(settings, model)),
            )
        } finally {
            processingStatus.value = null
        }
    }

    internal suspend fun loadCompactedMessageView(conversation: Conversation): CompactedMessageView {
        val compaction = service.conversationRepo.getCompaction(conversation.id)
            ?: return CompactedMessageView(
                messages = conversation.currentMessages,
                compaction = null,
                rawTailStartIndex = 0,
            )
        val view = ContextCompactionView.build(conversation, compaction)
        if (view.compaction == null) {
            Log.w(
                TAG,
                "Compaction for ${conversation.id} no longer resolves " +
                    "(sourceEnd=${compaction.sourceEndNodeId}, tailStart=${compaction.tailStartNodeId}, " +
                    "nodes=${conversation.messageNodes.size}); clearing",
            )
            service.conversationRepo.clearCompaction(conversation.id)
        }
        return view
    }

    /**
     * Drops the stored compaction only when [after] no longer carries the compacted prefix
     * that [before] had. Mutations confined to the raw tail keep the compaction.
     */
    internal suspend fun clearCompactionIfPrefixChanged(
        conversationId: Uuid,
        before: List<MessageNode>,
        after: List<MessageNode>,
        reason: String,
    ) {
        val compaction = service.conversationRepo.getCompaction(conversationId) ?: return
        if (ContextCompactionView.compactedPrefixUnchanged(compaction, before, after)) return
        Log.i(TAG, "Clearing compaction for $conversationId: compacted prefix changed ($reason)")
        service.conversationRepo.clearCompaction(conversationId)
    }

    /**
     * Returns the freshly created compaction, or `null` when the tail boundary did not
     * advance (a no-op -- see the check below). `null` lets callers tell a no-op apart from a
     * real compaction, which matters for [CompactedMessageView.newlyCreatedAutoCompaction]:
     * that field must stay unset for a no-op, or the UI attaches a "context compacted" card
     * for a compaction that never happened.
     */
    private suspend fun createAutomaticCompaction(
        conversation: Conversation,
        currentView: CompactedMessageView,
        settings: Settings,
        targetTokens: Int,
        keepRecentToolCalls: Int,
        maxTailTokens: Int? = null,
        /** Mid-turn: the reply still being written (see prepareMessagesForGeneration). */
        inFlightIndex: Int? = null,
    ): ConversationCompaction? {
        if (conversation.messageNodes.size < 2) {
            throw IllegalStateException(service.context.getString(R.string.chat_page_compress_not_enough_messages))
        }

        val plan = automaticCompactionPlan(
            messages = conversation.currentMessages,
            storedSummary = currentView.compaction?.let(ContextCompactionView::summaryMessage),
            rawTailStartIndex = currentView.rawTailStartIndex,
            keepRecentToolCalls = keepRecentToolCalls,
            maxTailTokens = maxTailTokens,
            inFlightIndex = inFlightIndex,
        )
        val rawTailStartIndex = plan.tailStartIndex
        // Mid-turn with nothing before the request left to fold: no summary, and no failure.
        if (inFlightIndex != null && rawTailStartIndex <= currentView.rawTailStartIndex) {
            Log.i(TAG, "Automatic compaction skipped for ${conversation.id}: mid-turn, nothing before the request to fold")
            return null
        }

        // A subsequent compaction may legitimately consume the final raw tail message,
        // leaving the persisted summary as the only request-context prefix. The summary
        // entity uses a null tailStartNodeId to represent this boundary at messageNodes.size.
        if (rawTailStartIndex !in 1..conversation.messageNodes.size) {
            throw IllegalStateException(service.context.getString(R.string.chat_page_compress_not_enough_messages))
        }
        // The boundary can fail to advance even after the skip-guard one level up in
        // handleAutomaticCompaction (e.g. a provider-reported boundary racing a tool result
        // that has not been appended yet). That is a no-op, not a failure: keep the existing
        // compaction unchanged instead of aborting the whole turn with an exception that
        // propagates out of onAfterToolExecution. automaticCompactionNoOpResult still throws
        // when there is no existing compaction to fall back to -- unreachable in practice (it
        // would require rawTailStartIndex == 0 in a conversation that already passed the
        // messageNodes.size < 2 guard above), but the return type demands a decision. Return
        // null rather than that existing compaction: the caller cannot otherwise tell this
        // no-op apart from a freshly created compaction (see the kdoc above).
        if (rawTailStartIndex <= currentView.rawTailStartIndex) {
            Log.i(
                TAG,
                "Automatic compaction no-op for ${conversation.id}: rawTailStartIndex=$rawTailStartIndex " +
                    "did not advance past currentView.rawTailStartIndex=${currentView.rawTailStartIndex}",
            )
            automaticCompactionNoOpResult(currentView.compaction)
            return null
        }

        val messagesToCompress = roomSummaryInput(
            plan.source, conversation, bridged = me.rerere.rikkahub.data.ai.tools.boundToOthersTelegramChat(conversation.id),
        )
        // Nothing left to summarise (a bridged room whose range is only standup rounds): no
        // summary, no failure; the turn goes on with what it has.
        if (messagesToCompress.isEmpty()) {
            Log.i(TAG, "Automatic compaction skipped for ${conversation.id}: nothing to summarise once standups are left out")
            return null
        }
        return generateAndStoreCompaction(
            conversation = conversation,
            settings = settings,
            messagesToCompress = messagesToCompress,
            rawTailStartIndex = rawTailStartIndex,
            additionalPrompt = "",
            targetTokens = targetTokens.coerceAtLeast(1),
            isAuto = true,
        )
    }

    internal fun automaticCompactionTriggerTokens(settings: Settings, model: Model): Int? =
        when (settings.autoCompactionThresholdMode) {
            AutoCompactionThresholdMode.PERCENT -> compactionTriggerFromWindow(
                windowTokens = settings.resolveContextLength(model),
                percent = settings.autoCompactionThresholdPercent,
            )
            AutoCompactionThresholdMode.TOKENS ->
                (settings.autoCompactionThresholdTokensK
                    .coerceAtLeast(1)
                    .toLong() * 1_000L)
                    .coerceAtMost(Int.MAX_VALUE.toLong())
                    .toInt()
        }

    /**
     * Keep the persisted compaction summary request-only, but show the user the automatic
     * compression as an executed tool on the assistant message that triggered it.
     */
    internal fun attachAutomaticCompactionPresentation(
        conversationId: Uuid,
        messageId: Uuid,
        compaction: ConversationCompaction,
    ) {
        service.updateConversationState(conversationId) { current ->
            ContextCompactionPresentation.attachToMessage(
                conversation = current,
                messageId = messageId,
                tool = ContextCompactionPresentation.createTool(compaction),
            )
        }
    }

    suspend fun compressConversation(
        conversationId: Uuid,
        conversation: Conversation,
        additionalPrompt: String,
        targetTokens: Int,
        keepRecentMessages: Int = 32
    ): Result<Unit> {
        val releaseForegroundWork = service.foregroundWorkTracker.acquire()
        return runCatching {
            service.awaitForegroundWorkReady()
            service.compactionMutexFor(conversationId).withLock {
                val latestConversation = service.getConversationFlow(conversationId).value
                    .takeIf { it.messageNodes.isNotEmpty() }
                    ?: conversation
                val allMessages = latestConversation.currentMessages
                if (allMessages.isEmpty()) {
                    throw IllegalStateException(
                        service.context.getString(R.string.chat_page_compress_not_enough_messages)
                    )
                }
                val settings = me.rerere.rikkahub.data.datastore.loadedSettings(service.settingsStore.settingsFlow)
                val chatModel = settings.findModelById(
                    latestConversation.chatModelId
                        ?: settings.getAssistantById(latestConversation.assistantId)?.chatModelId
                        ?: settings.chatModelId,
                )
                if (!compactsChatOn(settings, chatModel)) {
                    throw IllegalStateException(
                        service.context.getString(R.string.chat_page_compress_on_device_needs_model)
                    )
                }

                val currentView = loadCompactedMessageView(latestConversation)
                // The retained-message setting is an upper bound. If a short conversation has
                // fewer nodes than the requested tail but still overflowed because of a huge tool
                // result, compact every node instead of rejecting the manual operation.
                val requestedTailStart = if (keepRecentMessages in 1 until allMessages.size) {
                    allMessages.size - keepRecentMessages
                } else {
                    allMessages.size
                }
                // Existing compactions already cover the raw prefix. Advance their boundary only;
                // regenerating from all raw history is both needlessly expensive and can overflow
                // the compression model before it gets a chance to summarize anything.
                val rawTailStartIndex = maxOf(
                    currentView.rawTailStartIndex,
                    requestedTailStart,
                )
                val messagesToCompress = buildList {
                    currentView.compaction?.let { add(ContextCompactionView.summaryMessage(it)) }
                    addAll(
                        roomSummaryInput(
                            allMessages.subList(currentView.rawTailStartIndex, rawTailStartIndex),
                            latestConversation,
                            bridged = me.rerere.rikkahub.data.ai.tools.boundToOthersTelegramChat(conversationId),
                        )
                    )
                }

                // Nothing left to summarise (a bridged room whose range is only standup rounds):
                // Compress does nothing rather than fail.
                if (messagesToCompress.isEmpty()) {
                    Log.i(TAG, "Compress skipped for $conversationId: nothing to summarise once standups are left out")
                    return@withLock
                }
                generateAndStoreCompaction(
                    conversation = latestConversation,
                    settings = settings,
                    messagesToCompress = messagesToCompress,
                    rawTailStartIndex = rawTailStartIndex,
                    additionalPrompt = additionalPrompt,
                    targetTokens = targetTokens.coerceAtLeast(1),
                    isAuto = false,
                )
                Unit
            }
        }.also {
            releaseForegroundWork()
        }
    }

    fun compressConversationAsync(
        conversationId: Uuid,
        conversation: Conversation,
        additionalPrompt: String,
        targetTokens: Int,
        keepRecentMessages: Int = 32,
    ): Deferred<Result<Unit>> = service.appScope.async {
        compressConversation(
            conversationId = conversationId,
            conversation = conversation,
            additionalPrompt = additionalPrompt,
            targetTokens = targetTokens,
            keepRecentMessages = keepRecentMessages,
        ).onFailure {
            service.addError(
                it,
                conversationId = conversationId,
                title = service.context.getString(R.string.error_title_compress_conversation),
            )
        }
    }

    private suspend fun generateAndStoreCompaction(
        conversation: Conversation,
        settings: Settings,
        messagesToCompress: List<UIMessage>,
        rawTailStartIndex: Int,
        additionalPrompt: String,
        targetTokens: Int,
        isAuto: Boolean,
    ): ConversationCompaction = withCompactionTimeout(COMPACTION_TOTAL_TIMEOUT_MS, "total") {
        require(messagesToCompress.isNotEmpty()) { "No messages selected for compression" }
        require(rawTailStartIndex in 1..conversation.messageNodes.size) {
            "Invalid compaction boundary"
        }

        // A sealed run's summary goes out without the provider's built-in tools.
        val model = compactionModelFor(settings, conversation.id)
            ?: throw IllegalStateException(compressionModelUnavailableMessage())
        val provider = model.findProvider(settings.providers)
            ?: throw IllegalStateException("Provider not found")
        // Same defence as handleLlmTurn — refuse to compress against a disabled provider.
        // resolveCompressionModel already skips disabled providers, so this only guards against
        // a provider being disabled between resolution and this point.
        if (!provider.enabled) {
            throw IllegalStateException(
                "Provider '${provider.name}' is disabled — cannot compress. " +
                    "Re-enable it in Settings → Providers, or set a different compression model."
            )
        }

        val providerHandler = service.providerManager.getProviderByType(provider)
        // In token-threshold mode the user has supplied an explicit request-size ceiling for
        // this model family. Prefer it over missing/stale provider metadata. In percent mode we
        // still use the model's advertised context, falling back to the planner's conservative
        // default when a provider does not publish one.
        val compressionContextLength = compactionContextLength(settings, model)
        val hasExplicitCompressionContext = settings.autoCompactionThresholdMode ==
            AutoCompactionThresholdMode.TOKENS
        val inputBudgetTokens = ContextCompactionPlanner.inputBudgetTokens(
            contextLength = compressionContextLength,
            targetTokens = targetTokens,
            allowFullContext = hasExplicitCompressionContext,
        )
        val mapInputBudgetTokens = ContextCompactionPlanner.mapInputBudgetTokens(
            inputBudgetTokens = inputBudgetTokens,
            allowLargeContext = hasExplicitCompressionContext,
        )
        val rawContextRetentionReport = ContextCompactionPlanner.rawContextRetentionReport(
            conversation.currentMessages.drop(rawTailStartIndex)
        )
        // Reserve roughly one third of the configured target for a deterministic ledger of
        // completed tool results. This remains in the request even if the model's prose summary
        // ignores a tool record.
        // audit/rooms P5 - a room transcript is several voices in one history. The summarizer is
        // told who produced each turn, and the contract below forbids merging them; without both,
        // every later turn reads a peer's claim as its own previous statement.
        val speakerNames = settings.assistants.associate { it.id to it.name }
        val hasSpeakers = messagesToCompress.any { it.speakerId != null }
        fun speakerLabelOf(message: me.rerere.ai.ui.UIMessage): String? {
            val id = message.speakerId ?: return null
            return speakerNames[id]?.takeIf { it.isNotBlank() }
        }
        val toolDigest = ContextCompactionPlanner.mandatoryToolExecutionDigest(
            messages = messagesToCompress,
            maxTokens = (targetTokens / 3).coerceAtLeast(1),
        )
        // The deterministic tool digest is appended after the model response. It does not
        // consume the model's output budget, so keep the configured prose target intact.
        val modelSummaryTargetTokens = targetTokens.coerceAtLeast(1)

        suspend fun compressSources(
            sources: List<String>,
            requestedTargetTokens: Int,
        ): String {
            val contentToCompress = sources.joinToString("\n\n")
            val prompt = buildString {
                // Put this before the editable prompt and the source material so it remains a
                // top-level instruction even when a user wrote a minimal custom template.
                append(ContextCompactionPlanner.requiredToolRetentionInstructions())
                appendLine()
                appendLine()
                append(ContextCompactionPlanner.requiredSummaryStructureInstructions())
                if (hasSpeakers) {
                    appendLine()
                    appendLine()
                    append(ContextCompactionPlanner.requiredSpeakerRetentionInstructions())
                }
                if (rawContextRetentionReport.isNotBlank()) {
                    appendLine()
                    appendLine()
                    appendLine(
                        "SCOPE NOTE: This request summarizes only a prefix of the conversation. " +
                            "Completed tool calls remain verbatim after the generated summary. " +
                            "Do not claim that the whole conversation has no tool calls."
                    )
                }
                appendLine()
                appendLine()
                append(
                    settings.compressPrompt.applyPlaceholders(
                        "content" to contentToCompress,
                        "target_tokens" to requestedTargetTokens.toString(),
                        "additional_context" to if (additionalPrompt.isNotBlank()) {
                            "Additional instructions from user: $additionalPrompt"
                        } else "",
                        "locale" to Locale.getDefault().displayName
                    )
                )
            }

            val result = withCompactionTimeout(COMPACTION_REQUEST_TIMEOUT_MS, "request") {
                providerHandler.generateBackgroundText(
                    source = "compaction", conversationId = conversation.id.toString(),
                    providerSetting = provider,
                    messages = listOf(UIMessage.user(prompt)),
                    params = backgroundTextGenerationParams(model).copy(
                        maxTokens = requestedTargetTokens,
                    ),
                )
            }

            return result.message.toText().trim()
                .takeIf { it.isNotBlank() }
                ?: throw IllegalStateException("Failed to generate compressed summary")
        }

        // Ordinary compression is a map pass over a small number of large groups. The full
        // source is used whenever it fits within a reasonable request count. Providers that omit
        // context metadata can otherwise turn one large tool result into dozens of tiny serial
        // requests, so switch to the bounded per-tool preview only for that pathological plan.
        val fullSources = messagesToCompress.map {
            ContextCompactionPlanner.sourceText(it, speakerLabelOf(it))
        }
        val fullSourceGroups = ContextCompactionPlanner.partitionSources(
            sources = fullSources,
            maxInputTokens = mapInputBudgetTokens,
        )
        var sourceGroups = fullSourceGroups
        var usingMapPreviews = false
        if (fullSourceGroups.size > MAX_FULL_CONTEXT_MAP_GROUPS) {
            val previewSources = messagesToCompress.map {
                ContextCompactionPlanner.mapSourceText(it, speakerLabelOf(it))
            }
            val previewGroups = ContextCompactionPlanner.partitionSources(
                sources = previewSources,
                maxInputTokens = mapInputBudgetTokens,
            )
            if (previewGroups.size < fullSourceGroups.size) {
                sourceGroups = previewGroups
                usingMapPreviews = true
            }
        }
        check(sourceGroups.isNotEmpty()) { "No usable messages selected for compression" }
        Log.i(
            TAG,
            "Compaction plan: model=${model.modelId}, contextLimit=" +
                "${compressionContextLength ?: "default"}, inputBudget=$mapInputBudgetTokens, " +
                "fullGroups=${fullSourceGroups.size}, selectedGroups=${sourceGroups.size}, " +
                "parallelism=$MAX_PARALLEL_COMPACTION_REQUESTS, mapPreviews=$usingMapPreviews",
        )

        suspend fun compressGroups(
            groups: List<List<String>>,
            requestedTargetTokens: Int,
        ): List<String> = groups
            .chunked(MAX_PARALLEL_COMPACTION_REQUESTS)
            .flatMap { batch ->
                coroutineScope {
                    batch.map { group ->
                        async(Dispatchers.IO) {
                            compressSources(group, requestedTargetTokens)
                        }
                    }.awaitAll()
                }
            }

        var reductionPasses = 0
        var finalSummary: String? = null
        while (finalSummary == null) {
            val passTargetTokens = if (sourceGroups.size == 1) {
                modelSummaryTargetTokens.coerceAtMost(COMPACTION_MAX_REQUEST_OUTPUT_TOKENS)
            } else {
                ContextCompactionPlanner.mapOutputTargetTokens(
                    finalTargetTokens = ContextCompactionPlanner.intermediateTargetTokens(
                        finalTargetTokens = modelSummaryTargetTokens,
                        inputBudgetTokens = mapInputBudgetTokens,
                    ),
                    groupCount = sourceGroups.size,
                    maxPerRequestTokens = COMPACTION_MAX_REQUEST_OUTPUT_TOKENS,
                )
            }
            Log.i(
                TAG,
                "Compaction pass ${reductionPasses + 1}: groups=${sourceGroups.size}, " +
                    "targetTokens=$passTargetTokens",
            )
            val summaries = compressGroups(sourceGroups, passTargetTokens)
            val combinedSummary = summaries.joinToString("\n\n")
            if (
                summaries.size == 1 ||
                ContextCompactionPlanner.estimateTokens(combinedSummary) <= mapInputBudgetTokens
            ) {
                // Preserve group order. For the common two-group case this is the final result,
                // so no extra reduce request is needed.
                finalSummary = combinedSummary
                continue
            }

            sourceGroups = ContextCompactionPlanner.partitionSources(
                sources = summaries,
                maxInputTokens = mapInputBudgetTokens,
            )
            reductionPasses++
            check(reductionPasses <= 12) {
                "Compression model did not reduce the conversation enough to merge its summaries"
            }
        }

        val expectedBoundary = conversation.messageNodes
            .take(rawTailStartIndex)
            .map { node -> node.id to node.currentMessage.id }
        val latestBoundary = service.getConversationFlow(conversation.id).value.messageNodes
            .take(rawTailStartIndex)
            .map { node -> node.id to node.currentMessage.id }
        check(expectedBoundary == latestBoundary) {
            "Conversation changed while context was being compressed"
        }

        val compaction = ConversationCompaction(
            conversationId = conversation.id,
            summary = listOfNotNull(
                finalSummary,
                toolDigest.takeIf { it.isNotBlank() },
                rawContextRetentionReport.takeIf { it.isNotBlank() },
            )
                .joinToString("\n\n"),
            tailStartNodeId = conversation.messageNodes.getOrNull(rawTailStartIndex)?.id,
            sourceEndNodeId = conversation.messageNodes[rawTailStartIndex - 1].id,
            summaryModelId = model.id,
            isAuto = isAuto,
            sourceTokenEstimate = ContextBudgetPlanner.estimateInputTokens(messagesToCompress, model.modelId),
            createdAt = Instant.now(),
        )
        service.conversationRepo.upsertCompaction(compaction)
        compaction
    }
}

/**
 * The trigger for percentage-based auto-compaction.
 *
 * An unknown context window used to make the trigger null, which switched auto-compaction OFF:
 * the turn then grew unchecked until the provider rejected the request, with no compaction
 * attempt and nothing shown to the user. An unknown window now assumes
 * [UNKNOWN_WINDOW_TRIGGER_TOKENS] instead of disabling the safeguard. The planner's 8,192 floor
 * put the trigger near 6.5K, under Axon's own prompt and tool schemas, so such a model compacted
 * at every turn start; a window that really is smaller still overflows, and the context-limit
 * retry (which plans with the 8K floor) compacts then. Pure so the rule is testable without a
 * ChatService.
 */
internal fun compactionTriggerFromWindow(
    windowTokens: Int?,
    percent: Int,
    fallbackTokens: Int = UNKNOWN_WINDOW_TRIGGER_TOKENS,
): Int {
    val length = windowTokens?.takeIf { it > 0 } ?: fallbackTokens
    // F7 - a 1M-token model would wait until 800K tokens: answers degrade long before that
    // (Anthropic compacts for quality, not only for room; Chroma's context-rot study saw it in all
    // 18 models), and every turn re-sends the lot. The percent still rules smaller windows.
    return (length.toLong() * percent.coerceIn(5, 95) / 100L)
        .coerceAtMost(AUTO_COMPACTION_MAX_TRIGGER_TOKENS)
        .coerceAtLeast(1L)
        .toInt()
}

/** Automatic compaction starts by here at the latest, however large the window. */
internal const val AUTO_COMPACTION_MAX_TRIGGER_TOKENS = 150_000L

/** The window the percentage trigger assumes when the model's own window is unknown. */
internal const val UNKNOWN_WINDOW_TRIGGER_TOKENS = 32_768

/**
 * Turn start (and a room wave): whether the request about to go out is already at or over the
 * automatic compaction trigger, so it is compacted before the first step instead of mid-task -
 * or, in a text-only stretch or a room, never. Anchored on the provider's own count for the
 * newest reply that has one, plus an estimate of only what came after it (the new message, a
 * pasted document). A count taken before the stored compaction no longer describes the request,
 * so it is not used. Never while a tool call still waits for approval or its run: compaction
 * could fold the message that holds it into the summary.
 */
internal fun overCompactionTriggerAtTurnStart(
    messages: List<UIMessage>,
    triggerTokens: Int?,
    compactedAtMs: Long?,
): Boolean {
    if (triggerTokens == null) return false
    val waiting = messages.any { message ->
        message.parts.any { it is me.rerere.ai.ui.UIMessagePart.Tool && !it.isExecuted }
    }
    if (waiting) return false
    // Measured on what the request will carry: a Daily brief sends only its own run, so the old
    // days' usage must not summarize every earlier brief before it starts.
    val request = messages.fromLastDailyBrief()
    // The same message ContextBudgetPlanner.estimateInputTokens anchors on.
    val anchor = request.lastOrNull { message ->
        val usage = message.usage
        usage != null && (usage.totalTokens > 0 || usage.promptTokens + usage.completionTokens > 0)
    } ?: return false
    if (compactedAtMs != null) {
        val anchorMs = (anchor.finishedAt ?: anchor.createdAt)
            .toInstant(kotlinx.datetime.TimeZone.currentSystemDefault())
            .toEpochMilliseconds()
        if (anchorMs < compactedAtMs) return false
    }
    return ContextBudgetPlanner.estimateInputTokens(request) >= triggerTokens
}

/** Where an automatic compaction's kept tail starts, and what it summarizes. */
internal class AutomaticCompactionPlan(val tailStartIndex: Int, val source: List<UIMessage>)

/**
 * Plans an automatic compaction: the stored summary plus the raw messages before the new tail.
 *
 * The Daily brief's chat: the model only ever sees the newest brief turn onward
 * ([fromLastDailyBrief]), so while that turn is still raw it is where raw history starts. The
 * planner caps the tail at the newest user turn only when raw history sits before that turn, which
 * the old raw days always would - the run's own older steps could then never fold. Started at the
 * brief turn, they fold like any chat's (the last tool calls stay; keep 0 folds the whole run), and
 * the source is that run alone: no older summary, no earlier day. A summary right before a brief
 * turn therefore always covers that brief's own run.
 */
internal fun automaticCompactionPlan(
    messages: List<UIMessage>,
    storedSummary: UIMessage?,
    rawTailStartIndex: Int,
    keepRecentToolCalls: Int,
    maxTailTokens: Int?,
    /** Mid-turn: the reply still being written; it and its request stay raw. */
    inFlightIndex: Int? = null,
): AutomaticCompactionPlan {
    val brief = messages.indexOfLast { it.isDailyBriefTurn() }.takeIf { it >= rawTailStartIndex }
    val tail = ContextCompactionPlanner.automaticTailStartIndex(
        messages = messages,
        rawTailStartIndex = brief ?: rawTailStartIndex,
        keepRecentToolCalls = keepRecentToolCalls,
        maxTailTokens = maxTailTokens,
        inFlightIndex = inFlightIndex,
    )
    val source = if (brief == null) {
        listOfNotNull(storedSummary) + messages.subList(rawTailStartIndex, maxOf(tail, rawTailStartIndex))
    } else {
        messages.subList(brief, maxOf(tail, brief)).toList()
    }
    return AutomaticCompactionPlan(tailStartIndex = tail, source = source)
}

/**
 * Rooms: what a summary everyone reads is made from. Whispers (and their answers) are for one
 * member and always stay out. In a room bridged to someone else's chat ([bridged]) the app's
 * standup rounds, which carry his day, stay out too (judged on the whole room, so the replies at
 * the start of a slice whose standup came before it go as well); his own rooms keep them.
 */
internal fun roomSummaryInput(
    messages: List<me.rerere.ai.ui.UIMessage>,
    conversation: me.rerere.rikkahub.data.model.Conversation,
    bridged: Boolean,
): List<me.rerere.ai.ui.UIMessage> {
    if (!conversation.roomMode.isRoom) return messages
    val host = conversation.roomHostId ?: conversation.assistantId
    val inStandupRound = if (bridged) me.rerere.rikkahub.room.RoomHistory.standupRoundIds(conversation.currentMessages) else emptySet()
    return messages.filter { me.rerere.rikkahub.room.RoomProjection.whisperFor(it, host) == null && it.id !in inStandupRound }
}
