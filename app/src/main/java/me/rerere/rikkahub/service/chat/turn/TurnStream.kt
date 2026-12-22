package me.rerere.rikkahub.service.chat.turn

import android.util.Log
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onCompletion
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.ai.ContextBudgetPlanner
import me.rerere.rikkahub.data.ai.ContextCompactionView
import me.rerere.rikkahub.data.ai.GenerationChunk
import me.rerere.rikkahub.data.ai.ReflectionPolicy
import me.rerere.rikkahub.data.ai.transformers.Base64ImageToLocalFileTransformer
import me.rerere.rikkahub.data.ai.transformers.RegexOutputTransformer
import me.rerere.rikkahub.data.ai.transformers.ThinkTagTransformer
import me.rerere.rikkahub.service.AuxJobKind
import me.rerere.rikkahub.service.ContinueMode
import me.rerere.rikkahub.service.compactsChatOn
import me.rerere.rikkahub.service.fromLastDailyBrief
import me.rerere.rikkahub.service.inputTransformers
import me.rerere.rikkahub.service.othersInputTransformers

private const val TAG = "ChatService"

/** The longest a call with side effects waits for its "started" mark to be saved (one Room write, normally). */
private const val TOOL_START_SAVE_WAIT_MS = 5_000L

private val outputTransformers by lazy {
    listOf(
        ThinkTagTransformer,
        Base64ImageToLocalFileTransformer,
        RegexOutputTransformer,
    )
}

/** The call into the generation loop, what the loop asks back while it runs, and its chunks. */
internal class TurnStream(
    private val host: TurnHost,
    private val ctx: TurnContext,
    private val history: TurnHistory,
    private val inputs: TurnInputs,
    private val writeBack: TurnWriteBack,
    private val progress: TurnProgress,
) {
    private val conversationId = ctx.conversationId
    private val settings = ctx.settings
    private val assistant = ctx.assistant
    private val model = ctx.model
    private val othersTurn = ctx.othersTurn
    private val messageRange = ctx.attempt.messageRange
    private val reflectionNote = ctx.attempt.reflectionNote
    private val continueReplyId = ctx.attempt.continueReplyId
    private val continueMode = ctx.attempt.continueMode
    private val roomTurn = ctx.attempt.roomTurn
    private val conversation = history.conversation
    private val session = history.session
    private val view = history.view
    private val messagesForGeneration = history.messagesForGeneration
    private val end = TurnEnd(host, ctx, history, writeBack, progress)

    suspend fun collect() {
        openStream().onCompletion { completionCause ->
            end.onStreamEnd(completionCause)
        }.collect { chunk ->
            when (chunk) {
                is GenerationChunk.Messages -> {
                    writeBack.take(chunk)
                    sendLiveUpdate(chunk)
                }
            }
        }
    }

    private suspend fun openStream(): Flow<GenerationChunk> = host.generationLoop.generateText(
        // E1 - the owner's mid-task notes (1:1 chats; a room has its own nudges).
        steering = if (roomTurn == null) {
            {
                host.takeSteerNotes(conversationId)?.map { it.text }.orEmpty()
                    .also { if (it.isNotEmpty()) host.persistQueuedInput(conversationId) }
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
        maxSteps = ctx.attempt.maxStepsOverride ?: me.rerere.rikkahub.data.ai.limits.ToolRuntimeLimits
            .effectiveMaxToolSteps(conversationId.toString()),
        turnDeadlineMs = ctx.turnDeadline,
        turnClock = ctx.clock,
        // Read once per call so the surface that wrote the addendum (Telegram bot,
        // anything else) gets its runtime context into the system prompt without
        // having to plumb a parameter all the way through sendMessage. Returns null
        // for in-app conversations that didn't register one.
        systemAddendum = listOfNotNull(history.systemAddendum, reflectionNote?.let { "## Reflection\n$it" })
            .joinToString("\n\n").ifBlank { null },
        continuityNote = history.continuitySnippet,
        // audit/rooms P3 - stable group rules in the system prefix + the per-wake cue as
        // a synthetic trailing user turn. Null for every 1:1 turn, so the request stays
        // byte-identical outside rooms.
        room = inputs.roomContext,
        // SOTA plan 6.3 - the retry re-plans with the reflection note.
        replanNote = reflectionNote,
        // The two approval questions for each tool call (ChatToolAutoApproval.kt).
        isHeadlessPerCallConsentBlock = { toolName, argsJson ->
            host.isHeadlessPerCallConsentBlock(conversationId, toolName, argsJson)
        },
        // Only he reads his personal data: refused in a turn he is not present for.
        refusesPersonalRead = { toolName, argsJson ->
            // C review m7: a workspace command counts /download only where this chat's workspace has it on.
            val download = toolName in me.rerere.rikkahub.data.ai.tools.ShellRisk.WORKSPACE_SHELLS &&
                host.workspaceDownloadOn(assistant.workspaceId)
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
        workspaceDownloadOn = { host.workspaceDownloadOn(assistant.workspaceId) },
        // Wave 1, B1: a Termux shell or ssh call in a turn he is not present for parks with a card.
        parksWhenAway = { toolName -> me.rerere.rikkahub.service.chat.shellParksWhenAway(conversationId, toolName) },
        othersTurn = othersTurn,
        // With no owner chat set it also says how to make his own chat his again.
        othersRefusal = if (othersTurn) me.rerere.rikkahub.data.ai.tools.othersRefusalText() else me.rerere.rikkahub.data.ai.tools.OTHERS_REFUSAL,
        isToolAutoApproved = { toolName, chatGrantSuspended, yoloTripwire ->
            host.isToolAutoApproved(conversationId, toolName, chatGrantSuspended, yoloTripwire)
        },
        hostGrantLive = { host -> me.rerere.rikkahub.service.chat.hostGrantLive(conversationId, othersTurn, host) },
        pauseHostGrant = { host -> me.rerere.rikkahub.data.ai.tools.ToolApprovalAllowList.pauseHostGrant(conversationId, host) },
        hostGrantUsed = { host -> me.rerere.rikkahub.data.ai.tools.ToolApprovalAllowList.touchHostGrant(conversationId, host) },
        onAfterToolExecution = { generatedMessages ->
            compactAfterTools(generatedMessages)
        },
        onBeforeModelRequest = {
            host.awaitForegroundWorkReady()
        },
        onModelStepStart = { mark ->
            // Counted on the chat's copy of the reply, which keeps the folded steps in front.
            val folded = view.foldedReply?.takeIf { it.replyId == mark.tailId }?.parts?.size ?: 0
            progress.lastStepStart = mark.copy(partCount = mark.partCount + folded)
        },
        awaitToolStartSaved = { toolCallId, startedAt ->
            // Bounded: a save that cannot happen must not hold the call for good.
            kotlinx.coroutines.withTimeoutOrNull(TOOL_START_SAVE_WAIT_MS) {
                writeBack.savedToolStarts.first { "$toolCallId@$startedAt" in it }
            } ?: Log.w(TAG, "the started mark of $toolCallId was not saved in time; running it anyway")
        },
        messages = messagesForGeneration,
        tokenBudgetBaseline = inputs.tokenBudgetBaseline,
        assistant = inputs.turnAssistant,
        conversationId = conversationId,
        ephemeral = conversation.isEphemeral,
        conversationSystemPrompt = conversation.customSystemPrompt,
        conversationModeInjectionIds = conversation.modeInjectionIds,
        conversationLorebookIds = conversation.lorebookIds,
        workspaceCwd = conversation.workspaceCwd,
        continueReply = continueReplyId != null && continueMode == ContinueMode.TEXT,
        continueTask = continueReplyId != null && continueMode == ContinueMode.TASK,
        // The reflection retry (TurnRetries) takes over these stops; a summary first would
        // only be followed by more work in the same bubble. Rooms do not reflect: a
        // member keeps them, so its forced stop still gets its closing words.
        wrapUpStopReasons = if (
            roomTurn == null && settings.enableReflectionRetry && ctx.attempt.reflectionDepth == 0 &&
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
                val outcome = host.reflectOnMessages(conversationId, stopReason, generated)
                progress.reflectedDuringTurn = outcome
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
        memories = inputs.turnMemories,
        inputTransformers = buildList {
            // Someone else's turn: no OCR on his model, his phone's placeholders empty.
            addAll(if (othersTurn) othersInputTransformers else inputTransformers)
            add(host.templateTransformer)
            // His workspace (and its AGENTS.md notes) never reaches someone else's prompt.
            if (!othersTurn) add(host.workspaceReminderTransformer)
        },
        outputTransformers = outputTransformers,
        // Tool construction does real IO on the
        // caller: LocalTools.getTools reads skills off disk and BrowserPreferences
        // snapshotBlocking() is a runBlocking DataStore read. This argument list is
        // evaluated on appScope (Main) before the generation flow starts, so build
        // the tools on IO (the snapshotBlocking() doc's "all callers are background"
        // claim was false for this path).
        tools = inputs.turnTools,
    )

    /** After each tool step: the compacted list the loop goes on with, or null to go on as it is. */
    private suspend fun compactAfterTools(generatedMessages: List<UIMessage>): List<UIMessage>? =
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
            val actualPromptTokens = (generatedMessages.lastOrNull()?.usage ?: ctx.attempt.reenteredUsage)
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
            val triggerTokens = host.compactionController.automaticCompactionTriggerTokens(settings, model)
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
                writeBack.applyStreamedMessages()
                // The summary and the tail are read from the loop's own copy of the
                // turn: the chat can still lack the step that just ran (the stream's
                // buffer), and a view built from it dropped those results from the
                // loop's history. The reply being written is never summarised; only
                // its older steps can be left out of the request (foldInFlightReply).
                val loopCopy = ContextCompactionView.mergeGeneratedMessages(
                    conversation = host.getConversationFlow(conversationId).value,
                    generatedMessages = generatedMessages.withFoldedSteps(view.foldedReply),
                    inputSize = (view.compactedMessageView?.messages ?: messagesForGeneration).size,
                )
                val compacted = host.compactionController.prepareMessagesForGeneration(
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
                            host.compactionController.attachAutomaticCompactionPresentation(
                                conversationId = conversationId,
                                messageId = sourceMessage.id,
                                compaction = compaction,
                            )
                        }
                    // Memory SOTA program - durable facts from the fresh summary.
                    val distillHeadless = me.rerere.rikkahub.data.ai.tools.HeadlessConversations
                        .isHeadless(conversationId)
                    // Not from a chat someone else is in (their words).
                    if (!othersTurn) host.launchAuxJob(conversationId, AuxJobKind.COMPACTION_DISTILL) {
                        host.aux.distillMemoriesFromCompaction(
                            conversationId,
                            assistant,
                            compaction.summary,
                            headlessAtSchedule = distillHeadless,
                        )
                    }
                }
                view.compactedMessageView = compacted
                // The new view starts from the whole reply: what it folds, if anything, is all of it.
                view.foldedReply = compacted.foldedReply
                compacted.messages
            }
        }

    private fun sendLiveUpdate(chunk: GenerationChunk.Messages) {
        // 如果应用不在前台，发送 Live Update 通知
        // Coalesced: rebuilding + posting per streamed chunk fired ~20-100/s
        // and Android dropped most of them; ~1.3/s keeps it live and cheap.
        if (!host.isForeground.value && settings.displaySetting.enableNotificationOnMessageGeneration && settings.displaySetting.enableLiveUpdateNotification) {
            if (host.notifications.liveUpdateDue(conversationId)) {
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
                    if (roomTurn == null) host.notifications.sendLiveUpdateNotification(conversationId, chunk.messages, ctx.senderName)
                    else host.notifications.sendRoomLiveUpdateNotification(conversationId, host.rooms.roomPresenceFlow(conversationId).value, ctx.room?.roomMembers.orEmpty(), ctx.room?.roomNames.orEmpty(), ctx.attempt.speakerAssistantId)
                }.onFailure { Log.w(TAG, "live update notification failed", it) }
            }
        }
    }
}
