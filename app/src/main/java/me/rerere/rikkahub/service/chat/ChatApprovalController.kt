package me.rerere.rikkahub.service.chat

import android.util.Log
import kotlin.uuid.Uuid
import kotlinx.coroutines.Dispatchers
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.service.closeStaleApprovedTools
import me.rerere.rikkahub.service.afterPreviousGeneration
import me.rerere.ai.ui.finishPendingTools
import me.rerere.rikkahub.service.AppOrigin
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.cancelledToolByUser
import me.rerere.rikkahub.service.closeOrphanedTools
import me.rerere.rikkahub.service.findToolCallPart
import me.rerere.rikkahub.service.replaceToolCallPart
import me.rerere.rikkahub.service.rerunTimeoutMsFor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.finishUnresumableTools
import me.rerere.ai.ui.effectiveSource
import me.rerere.rikkahub.R
import me.rerere.rikkahub.browser.BrowserController
import me.rerere.rikkahub.data.ai.GenerationLoop
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import me.rerere.rikkahub.data.ai.tools.createSearchTools
import me.rerere.rikkahub.data.ai.tools.createSkillTools
import me.rerere.rikkahub.data.ai.tools.createWorkspaceTools
import me.rerere.rikkahub.data.preferences.isWorkspaceToolName
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.model.Assistant

/** Same tag value as the pre-split code so logcat continuity is kept. */
private const val TAG = "ChatService"

/**
 * I8.4 - tool-approval decisions, reruns and pending-tool repair extracted from
 * ChatService. It sees the engine only through [ApprovalHost] (B9);
 * handleToolApproval / rerunTool / repairOrphanedPendingToolsOnBoot stay public there
 * as one-line delegates (view models, receivers and boot paths call them).
 */
/**
 * The only tool a decision may grant: the one actually PENDING under
 * [toolCallId]. The name supplied by the caller is never trusted, and an id that is not
 * pending yields null so the caller grants nothing at all.
 */
/**
 * The app a screen-read "Always" is granted for: whatever was on screen when the owner tapped.
 * The tap happens inside this app, so that is usually us - a grant for our own package would be
 * useless for the app the owner meant, so it falls back to a chat-scoped grant instead.
 */
internal fun screenGrantTarget(foreground: String?, selfPackage: String): String? =
    foreground?.takeIf { it.isNotBlank() && it != selfPackage }

/**
 * T9: the app a screen-read "Always" on [pending] covers: the one stamped on the call when it
 * asked (its [me.rerere.rikkahub.data.ai.tools.ApprovalPoint]), the screen the card was about. The
 * owner taps inside Axon, so the screen at tap time is Axon itself; a call with no stamp gets a
 * chat-scoped grant.
 */
internal fun screenGrantPackage(pending: UIMessagePart.Tool, selfPackage: String): String? =
    if (pending.toolName !in me.rerere.rikkahub.data.ai.tools.ScreenReadGrants.APP_GRANTED) {
        null // a screenshot's "Always" is a chat grant (ScreenReadGrants.APP_GRANTED)
    } else {
        screenGrantTarget(me.rerere.rikkahub.data.ai.tools.ApprovalPoint.of(pending)?.packageName, selfPackage)
    }

internal fun pendingToolForGrant(
    tools: List<UIMessagePart.Tool>,
    toolCallId: String,
): UIMessagePart.Tool? = tools.firstOrNull { it.toolCallId == toolCallId && it.isPending }

/**
 * Why [part] may not be re-run, or null when it may. A personal read refused as not present (asked
 * for in someone else's chat): running it again from the tool sheet would leave his data in that
 * chat. Other refused calls keep today's behaviour.
 */
internal fun rerunRefusal(part: UIMessagePart.Tool): String? =
    if ((part.approvalState as? me.rerere.ai.ui.ToolApprovalState.Denied)?.effectiveSource == me.rerere.ai.ui.DenialSource.NOT_PRESENT) {
        "it was refused because you weren't the one asking; ask in your own chat"
    } else {
        null
    }

/**
 * Applies an approval decision to the PENDING part with [toolCallId]. A provider can reuse an id
 * across steps, so an executed part may share it; that part already ran and keeps its state.
 */
internal fun applyApprovalDecision(
    parts: List<UIMessagePart>,
    toolCallId: String,
    state: me.rerere.ai.ui.ToolApprovalState,
): List<UIMessagePart> = parts.map { part ->
    if (part is UIMessagePart.Tool && part.toolCallId == toolCallId && part.isPending) {
        part.copy(approvalState = state)
    } else part
}

/**
 * The grant an approval actually records. "Always" on a tool that never gets a permanent grant
 * ([me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults.allowsAlwaysAllow] is false: a shell,
 * a NO_ALWAYS_ALLOW tool such as web_fetch or run_js, an MCP relay) becomes a grant for this
 * chat. No surface sends one today: the card hides Always for those tools, Telegram's keyboard
 * has no Always and the web route refuses scope=always. This is the guard for any caller that
 * does, so a global entry never sits in Settings as "always allowed" while approving nothing.
 */
internal fun effectiveGrantScope(
    toolName: String,
    scope: ChatService.ApprovalScope,
): ChatService.ApprovalScope =
    if (scope == ChatService.ApprovalScope.Always &&
        !me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults.allowsAlwaysAllow(toolName)
    ) {
        ChatService.ApprovalScope.ChatScope
    } else {
        scope
    }

/**
 * His "Allow for this task / in this chat" on [part]. On a read of one host whose card offered
 * "Allow <host> for this task" (ToolApprovalDefaults.hostGrantOffered) it grants that host for the
 * task (C1), not the tool: the tool's other commands keep asking. It remembers [part] as the call
 * it was granted on (fix round 2: what happens after it decides whether it still holds). Every
 * surface that sends this scope is his: the app's card, an Allow from his own Telegram chat only,
 * the web companion after his phone confirms.
 */
internal fun recordChatScopeGrant(conversationId: Uuid, part: UIMessagePart.Tool) {
    val host = me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults.hostGrantOffered(part)
    if (host != null) {
        me.rerere.rikkahub.data.ai.tools.ToolApprovalAllowList.grantHostForTask(conversationId, host, origin = part.toolCallId)
    } else {
        me.rerere.rikkahub.data.ai.tools.ToolApprovalAllowList.grantForChat(conversationId, part.toolName)
    }
}

/**
 * [conversation] with his "I trust this chat" at [atMs]: the newest message with no unfinished
 * tool call (never a reply parked on an approval, whose place a room member's view moves) gets
 * [UIMessageAnnotation.OutsideTextCleared], replacing an older mark on it. Null when no message
 * qualifies.
 */
internal fun withOutsideTextCleared(conversation: Conversation, atMs: Long): Conversation? {
    val nodes = conversation.messageNodes
    val index = nodes.indexOfLast { node ->
        node.currentMessage.parts.none { part ->
            part is UIMessagePart.Tool && !part.isExecuted || part is UIMessagePart.ServerTool && !part.isFinished
        }
    }
    if (index < 0) return null
    val node = nodes[index]
    val message = node.currentMessage
    val marked = message.copy(
        annotations = message.annotations.filterNot { it is UIMessageAnnotation.OutsideTextCleared } +
            UIMessageAnnotation.OutsideTextCleared(atMs),
    )
    val updated = nodes.toMutableList()
    updated[index] = node.copy(messages = node.messages.map { if (it.id == message.id) marked else it })
    return conversation.copy(messageNodes = updated)
}

/**
 * A browser task may run for a few minutes from browser_open, and the wait for his answer counted:
 * a press he allowed later was refused, and so was the next call after a question he took his time
 * over, with the page still open. Any answer of his in the chat the page belongs to starts the time
 * again. Never for a run nobody attends, while it runs or in the chat it left behind ([title]), and
 * what a press would hit is still read again before it runs.
 */
internal fun reopenBrowserWindow(conversationId: Uuid, title: String) {
    if (HeadlessConversations.shouldAutoApprove(conversationId) || AppOrigin.isMachineChatTitle(title)) return
    // No time running (he stopped the task, or it is done): nothing to start again.
    if (BrowserController.currentTaskStartedAt == null) return
    if (BrowserController.isBound() && BrowserController.currentOwner() == conversationId.toString()) {
        BrowserController.startTaskWindow()
    }
}

/** How the reason starts when Telegram refuses a call that keeps failing: a no he did not give. */
internal const val REPEATED_FAILURE_DENIAL = "aborted_repeated_failure"

internal class ChatApprovalController(private val host: ApprovalHost) {
    /**
     * His "I trust this chat": outside text read in it so far no longer makes risky actions ask
     * (ShellRisk.untrustedSourceInChat). The mark is saved with the chat ([withOutsideTextCleared]).
     * Not while a reply is being written: the loop's next save would write over it. True when saved.
     */
    suspend fun trustOutsideText(conversationId: Uuid): Boolean =
        host.mutexFor(conversationId).withLock {
            // Hydrate first: a blank post-restart session saved back would overwrite the chat.
            host.ensureHydrated(conversationId)
            val session = host.getOrCreateSession(conversationId)
            if (session.isGenerating) return@withLock false
            val updated = withOutsideTextCleared(session.state.value, System.currentTimeMillis())
                ?: return@withLock false
            host.saveConversation(conversationId, updated)
            true
        }

    // ---- 处理工具调用审批 ----

    /** Scope of an "approve" decision. Once = this single tool call only. ChatScope =
     *  every future call of the same tool name in this conversation (until /new). Always =
     *  every future call of this tool name across the whole app, persisted to disk. */

    fun handleToolApproval(
        conversationId: Uuid,
        toolCallId: String,
        approved: Boolean,
        reason: String = "",
        answer: String? = null,
        scope: ChatService.ApprovalScope = ChatService.ApprovalScope.Once,
        toolName: String? = null,
    ) {
        val session = host.getOrCreateSession(conversationId)
        val convMutex = host.mutexFor(conversationId)
        // The tap already answered the prompt, wherever it came from.
        host.cancelToolApprovalNotification(conversationId)

        // Snapshot the prior generation job BEFORE the appScope.launch below replaces it
        // via setJob. session.setJob runs synchronously after launch returns; the launched
        // body is dispatched and runs LATER (Dispatchers.Main posts to the looper). So
        // calling session.getJob() inside the body would return THIS very job — and
        // cancelAndJoin would self-cancel the resume coroutine: saveConversation's first
        // suspend then throws CancellationException, the tool stays Pending, and the
        // generation never resumes. The YOLO toggle masked this because auto-approval
        // skips the Pending → handleToolApproval path entirely.
        val priorGenerationJob = session.getJob()

        // The broader-scope grant and the learned-suggestion stat are
        // recorded INSIDE the decision block below, once the pending part has been confirmed.
        // They used to run here, before the launch and before the pending check, keyed on the
        // CALLER-supplied toolName: a paired web client could POST any toolCallId/name to
        // /api and install a standing ChatScope or Always grant for a tool the user was never
        // shown. The write stays NonCancellable - a rapid second tap must not cancel it away -
        // it just happens after the decision is committed instead of before it is validated.

        val releaseForegroundWork = host.foregroundWorkTracker.acquire()
        val job = host.appScope.launch {
            try {
                host.awaitForegroundWorkReady()
                // Only a tap that actually resolved a pending tool may kick the
                // resume. A duplicate tap falls through the stale guard below and used to
                // start a second generation on the finished turn (extra billed request,
                // reply text merged into the same bubble).
                var decisionApplied = false
                // audit/rooms P5 - resolved inside the lock (the message list is trustworthy
                // there) but needed by the resume AFTER it, so it is declared out here.
                var parkedSpeaker: Uuid? = null
                // Rooms: the message that parked the tool (it may no longer be the last one).
                var parkedMessageId: Uuid? = null
                // He was not present for the turn that parked this call (someone else's Telegram
                // message, a turn the app started): the resume runs the rest of it the same way,
                // whoever answered (a Telegram Allow, an ask_user answer, an automatic deny).
                var resumeNotPresent = false
                // Wait for the running generation first, then take the lock: holding the lock
                // while waiting deadlocked a room round that needed it on its way out.
                afterPreviousGeneration(priorGenerationJob) {
                convMutex.withLock {
                    // Hydrate from disk if the in-memory session is empty (post-restart
                    // path). Without this, the snapshot read below sees an empty
                    // Conversation and the saveConversation downstream OVERWRITES the
                    // persisted Pending tool with empty content — silent data loss.
                    host.ensureHydrated(conversationId)
                    // audit/rooms P5 - resume as the member whose turn parked this tool. Without
                    // it a room answers an approval in the host's voice: the tool result lands in
                    // one member's turn and the generation that follows speaks as someone else.
                    // Null outside a room (or for an untagged legacy turn), so 1:1 is unchanged.
                    // The message holding the call that WAITS: a provider can reuse a call id, and
                    // an older reply with an executed call of that id is not the one to resume.
                    val parkedMessage = session.state.value.messageNodes
                        .firstOrNull { node ->
                            node.currentMessage.parts.any { part ->
                                part is UIMessagePart.Tool && part.toolCallId == toolCallId && part.isPending
                            }
                        }
                        ?.currentMessage
                    parkedSpeaker = parkedMessage?.speakerId
                    parkedMessageId = parkedMessage?.id

                    run {
                        val conversation = session.state.value
                        // Ignore double taps and stale approvals for completed or inactive tools.
                        // This is also the ONLY source of the name that
                        // may be granted: the caller-supplied toolName is untrusted, so the grant
                        // and the stat use the pending part's own name.
                        val pendingPart = pendingToolForGrant(
                            conversation.currentMessages.flatMap { it.getTools() },
                            toolCallId,
                        ) ?: run {
                            // The surfaces ask isPending first and say "already handled".
                            Log.i(TAG, "approval tap on $toolCallId: no longer pending, nothing to apply")
                            return@withLock
                        }
                        resumeNotPresent = me.rerere.rikkahub.data.ai.tools.parkedTurnNotPresent(
                            me.rerere.rikkahub.data.ai.tools.turnPresence(pendingPart),
                        ) { me.rerere.rikkahub.data.ai.tools.boundToOthersTelegramChat(conversationId) }
                        if (toolName != null && toolName != pendingPart.toolName) {
                            // A caller claiming a different tool than the one pending is the
                            // spoofing shape; the pending name always wins.
                            Log.w(
                                TAG,
                                "approval name mismatch: caller='$toolName' " +
                                    "pending='${pendingPart.toolName}' - granting the pending name",
                            )
                        }
                        val newApprovalState = when {
                            answer != null -> ToolApprovalState.Answered(answer)
                            approved -> ToolApprovalState.Approved
                            else -> ToolApprovalState.Denied(reason)
                        }

                        // Update the tool approval state on the SPECIFIC tool that was
                        // approved (already confirmed Pending above).
                        val updatedNodes = conversation.messageNodes.map { node ->
                            node.copy(
                                messages = node.messages.map { msg ->
                                    msg.copy(
                                        parts = applyApprovalDecision(msg.parts, toolCallId, newApprovalState),
                                    )
                                }
                            )
                        }
                        val updatedConversation = conversation.copy(messageNodes = updatedNodes)
                        host.saveConversation(conversationId, updatedConversation)
                        decisionApplied = true
                        // The decision is committed, so the grant may be recorded. Still on a
                        // NonCancellable appScope launch: the outer job can be cancelled by a
                        // rapid second tap, and a grant the user watched themselves make must
                        // survive that. Off Main like the stats write below (B9): the Always grant
                        // is a DataStore write that holds the store's lock while it runs.
                        if (approved && scope != ChatService.ApprovalScope.Once) {
                            host.appScope.launch(NonCancellable + Dispatchers.IO) {
                                runCatching { applyApprovalGrant(conversationId, pendingPart, effectiveGrantScope(pendingPart.toolName, scope)) }
                                    .onFailure { Log.w(TAG, "approval grant write failed", it) }
                            }
                        }
                        // Off Main: the store runs the update on the caller's dispatcher while it holds
                        // its lock, so from Main every other write waited for Main (for good in tests,
                        // whose Main queue is cleared between tests).
                        host.appScope.launch(NonCancellable + Dispatchers.IO) {
                            val decisionScope = if (approved) scope.name else null
                            runCatching {
                                host.toolApprovalStats.record(pendingPart.toolName, approved, decisionScope)
                            }.onFailure { Log.w(TAG, "approval stats write failed", it) }
                        }
                    }
                }
                }
                // Outside the mutex: kick off the resume generation if no tools remain pending.
                // (handleMessageComplete is a long-running flow collect; holding the mutex
                // through generation would block every subsequent state mutation for the turn.)
                val live = session.state.value
                // The parked reply as it stands before the resume writes into it (TurnDone).
                val replyBefore = host.replyMark(conversationId)
                val roomMember = live.roomMode.isRoom && parkedSpeaker != null && parkedMessageId != null
                // In a room, where members park on their own, only this member's message counts:
                // another member waiting on its own approval must not hold this one back.
                val pendingNow = live.messageNodes.any { node ->
                    (!roomMember || node.currentMessage.id == parkedMessageId) &&
                        node.currentMessage.parts.any { part ->
                            part is UIMessagePart.Tool && part.isPending
                        }
                }
                if (decisionApplied && !pendingNow && !resumeNotPresent && !reason.startsWith(REPEATED_FAILURE_DENIAL)) {
                    reopenBrowserWindow(conversationId, live.title)
                }
                val notPresent = resumeNotPresent && decisionApplied && !pendingNow
                if (notPresent) me.rerere.rikkahub.data.ai.tools.HeadlessConversations.beginAppTurn(conversationId)
                var resumed = false
                try {
                    if (decisionApplied && !pendingNow && roomMember) {
                        host.resumeRoomMember(conversationId, parkedSpeaker!!, parkedMessageId!!)
                        resumed = true
                    } else if (decisionApplied && !pendingNow) {
                        // The parked reply is written into again: what it cost before the park stays
                        // on it, and a Stop or a failure marks it (see reenterReply).
                        host.reenterReply(
                            conversationId,
                            parkedMessageId,
                            me.rerere.rikkahub.service.TurnAttempt(
                                speakerAssistantId = parkedSpeaker,
                                turnDeadlineMs = host.longTaskDeadline(conversationId),
                            ),
                        )
                        host.continueLongTask(conversationId)
                        resumed = true
                    }
                } finally {
                    if (notPresent) me.rerere.rikkahub.data.ai.tools.HeadlessConversations.endAppTurn(conversationId)
                }
                if (resumed) {
                    // One event per real resume: consumers (Telegram pump, TTS autoplay) relay the
                    // reply, so a duplicate tap or a tap that leaves other calls waiting sends none.
                    // An approval goes on with a turn already under way, wherever he gave it: the
                    // reply belongs where that turn came from (his app turn stays in the app).
                    host.emitTurnDone(
                        me.rerere.rikkahub.service.TurnDone(conversationId, replyBefore, startedInApp = session.turnStartedInApp),
                    )
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                host.endLongTaskOnFailure(conversationId)
                session.messageQueue.pause()
                host.addError(
                    e,
                    conversationId,
                    title = host.context.getString(R.string.error_title_tool_approval),
                    origin = me.rerere.rikkahub.service.ChatErrorOrigin.REPLY,
                )
            } finally {
                releaseForegroundWork()
            }
        }
        // A resume cancelled before it ran (Stop right after Approve, /new) skips its finally.
        job.invokeOnCompletion { releaseForegroundWork() }

        host.beginMainGeneration(conversationId)
        session.setJob(job, cancelPrevious = false)
    }

    /**
     * Whether [toolCallId] still waits for an answer. A tap on a card answered elsewhere (the app,
     * the shade, Telegram, before or after a restart) says "already handled" instead of doing
     * nothing. Reads the live chat, else the saved one, without opening a session.
     */
    suspend fun isPending(conversationId: Uuid, toolCallId: String): Boolean {
        val conversation = host.sessionOf(conversationId)?.state?.value?.takeIf { it.messageNodes.isNotEmpty() }
            ?: host.conversationRepo.getConversationById(conversationId)
            ?: return false
        return pendingToolForGrant(conversation.currentMessages.flatMap { it.getTools() }, toolCallId) != null
    }

    /**
     * A tap on a card (an approval or an ask_user answer): [handleToolApproval] when the call still
     * waits; false, with nothing applied, when it was already handled, so the surface says so.
     */
    suspend fun answerIfPending(
        conversationId: Uuid,
        toolCallId: String,
        approved: Boolean,
        reason: String = "",
        answer: String? = null,
        scope: ChatService.ApprovalScope = ChatService.ApprovalScope.Once,
        toolName: String? = null,
    ): Boolean {
        if (!isPending(conversationId, toolCallId)) return false
        handleToolApproval(conversationId, toolCallId, approved, reason, answer, scope, toolName)
        return true
    }

    /** The approval write for [scope], keyed on the PENDING part (never the
     *  caller's name). Runs only after `decisionApplied`. */
    private suspend fun applyApprovalGrant(
        conversationId: Uuid,
        pendingPart: UIMessagePart.Tool,
        scope: ChatService.ApprovalScope,
    ) {
        when (scope) {
            ChatService.ApprovalScope.ChatScope -> recordChatScopeGrant(conversationId, pendingPart)
            ChatService.ApprovalScope.Always -> grantAlwaysScope(conversationId, pendingPart)
            ChatService.ApprovalScope.Once -> Unit
        }
    }

    /** Always-scope grant for [toolName]. Workspace tools (the "workspace_" prefix,
     *  reserved by createWorkspaceTools) must NOT land in the global always-allow set -
     *  that set is checked in every workspace, so a global grant would silently override
     *  each workspace's own per-tool toggle. Route those through a per-workspace override
     *  instead, resolving the workspace the same way createWorkspaceToolsIfReady does
     *  (via the conversation's assistant). Fall back to a ChatScope-style grant (this
     *  conversation only) when no workspace is resolvable, never the global set. */
    private suspend fun grantAlwaysScope(conversationId: Uuid, pendingPart: UIMessagePart.Tool) {
        val toolName = pendingPart.toolName
        // "Always Allow" for a screen-READ tool must never become
        // an app-wide grant (a hostile turn could read every app on the phone forever). It
        // becomes an 8-hour grant for the package stamped on the call when it asked (T9); with
        // none (accessibility off, or Axon itself in front) it falls back to a chat-scoped
        // grant instead of silently granting nothing.
        if (me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults.isScopedScreenTool(toolName)) {
            val foregroundPackage = screenGrantPackage(pendingPart, host.context.packageName)
            if (foregroundPackage != null) {
                host.toolApprovalPreferences.grantScreenPackage(foregroundPackage)
                Log.i(TAG, "scoped screen grant for '$toolName' -> $foregroundPackage (8h)")
            } else {
                me.rerere.rikkahub.data.ai.tools
                    .ToolApprovalAllowList.grantForChat(conversationId, toolName)
            }
            return
        }
        if (isWorkspaceToolName(toolName)) {
            val conversation = host.conversationRepo.getConversationById(conversationId)
            val assistant = conversation?.let {
                me.rerere.rikkahub.data.datastore.loadedSettings(host.settingsStore.settingsFlow).getAssistantById(it.assistantId)
            }
            val workspaceId = assistant?.workspaceId?.toString()
            val granted = workspaceId != null &&
                host.workspaceRepository.setToolApproval(workspaceId, toolName, needsApproval = false)
            if (!granted) {
                // Workspace row missing (delete/grant race) or unresolvable - fall back to
                // the chat-scoped grant so the user's Always tap never silently does nothing.
                if (workspaceId != null) {
                    Log.w(TAG, "setToolApproval found no workspace row for '$workspaceId', falling back to chat-scoped grant for '$toolName'")
                }
                me.rerere.rikkahub.data.ai.tools
                    .ToolApprovalAllowList.grantForChat(conversationId, toolName)
            }
        } else {
            host.toolApprovalPreferences.grantAlways(toolName)
        }
    }

    /** Outcome of [rerunTool]. [Failure.message] is a short, non-localized diagnostic
     *  meant to be interpolated into a localized wrapper string in the UI, matching
     *  DirectModeActionRunner.StepResult.Failed's error strings. */

    /**
     * Re-executes the already-executed [UIMessagePart.Tool] identified by [toolCallId] in
     * [conversationId] and replaces its output in place. Modeled on the two existing
     * outside-the-generation-loop precedents: tryFastPathRoute's tool lookup + execute
     * above, and DirectModeActionRunner's guard + 60s timeout wrapping.
     *
     * Refuses while a generation job is active for the conversation, and holds the chat's job
     * slot itself while it runs, as a turn does: a message sent meanwhile queues behind it. A turn
     * started meanwhile used to write its older copy of the call back over the new result at its
     * next chunk (ContextCompactionView.mergeGeneratedMessages). Stop ends it like a turn.
     *
     * Runs on [appScope] rather than the caller's coroutine - like sendMessage,
     * handleToolApproval, and regenerateAtMessage - so the up-to-60s tool.execute() and the
     * persist step below survive the caller (the sheet's button scope) being cancelled by a
     * dismiss/navigate-away instead of losing the result silently.
     */
    suspend fun rerunTool(conversationId: Uuid, toolCallId: String): ChatService.RerunToolResult {
        val session = host.getOrCreateSession(conversationId)
        val result = kotlinx.coroutines.CompletableDeferred<ChatService.RerunToolResult>()
        synchronized(session) {
            if (session.isGenerating) {
                return ChatService.RerunToolResult.Failure("a generation is already running for this conversation")
            }
            val job = host.appScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                try {
                    result.complete(rerunToolInternal(conversationId, toolCallId))
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    result.completeExceptionally(e)
                }
            }
            // Stopped, or cancelled before it ran: the caller still gets an answer.
            job.invokeOnCompletion { result.complete(ChatService.RerunToolResult.Failure("stopped before it finished")) }
            session.setJob(job, cancelPrevious = false)
        }
        return result.await()
    }

    private suspend fun rerunToolInternal(conversationId: Uuid, toolCallId: String): ChatService.RerunToolResult {
        val session = host.getOrCreateSession(conversationId)
        // Pin the session for the rest of this function. The job slot rerunTool holds keeps it
        // in use too; the pin is kept for the write-back below.
        // acquire()/release() pins the same way addConversationReference does (refCount),
        // without touching isGenerating. Without this, the 5s idle-eviction timer
        // (ConversationSession.IDLE_TIMEOUT_MS) can remove the session out from under the
        // up-to-60s tool.execute() below the moment the user navigates away (that drops
        // ChatVM's reference), and the write-back at the end would silently land in a
        // freshly-recreated blank session instead. The fallback below still covers the
        // remaining edge case where the session is gone anyway (e.g. dropSession(), which
        // explicitly ignores refcount).
        session.acquire()
        try {
            // Only the fast lookup/validation below runs under the mutex - matching the
            // class doc's "persist boundaries only" contract. tool.execute() (up to 60s)
            // below runs UNLOCKED so a concurrent handleToolApproval/stopGeneration on this
            // conversation doesn't block on this rerun.
            val (toolPart, tool) = host.mutexFor(conversationId).withLock {
                // Re-resolve the session under the lock instead of trusting `session`
                // pinned above: dropSession() (e.g. /new) removes it from the map
                // regardless of refcount, so a racing caller could have dropped it and
                // had a fresh session recreated for the same conversationId while we
                // waited for this lock. Checking/reading through the stale object would
                // miss a generation that started on the replacement session.
                val liveSession = host.getOrCreateSession(conversationId)
                // This session's job is this re-run itself.
                if (liveSession !== session && liveSession.isGenerating) {
                    return ChatService.RerunToolResult.Failure("a generation is already running for this conversation")
                }

                host.ensureHydrated(conversationId)
                val conversation = liveSession.state.value
                val toolPart = findToolCallPart(conversation, toolCallId)
                    ?: return ChatService.RerunToolResult.Failure("tool call not found")
                if (!toolPart.isExecuted) {
                    return ChatService.RerunToolResult.Failure("tool has not completed its first run yet")
                }
                rerunRefusal(toolPart)?.let { return ChatService.RerunToolResult.Failure(it) }
                // A chat someone other than the owner talks in: only his safe list runs there, a Re-run included.
                if (me.rerere.rikkahub.data.ai.mcp.control.isOthersTurn(conversationId) &&
                    me.rerere.rikkahub.data.ai.tools.othersCallRefused(toolPart.toolName, toolPart.input)
                ) {
                    return ChatService.RerunToolResult.Failure(me.rerere.rikkahub.data.ai.tools.OTHERS_REFUSAL)
                }

                val hardlineReason = me.rerere.rikkahub.data.ai.tools.HardlineCommandGuard
                    .checkTool(toolPart.toolName, toolPart.input)
                if (hardlineReason != null) {
                    return ChatService.RerunToolResult.Failure("blocked: $hardlineReason")
                }

                val settings = me.rerere.rikkahub.data.datastore.loadedSettings(host.settingsStore.settingsFlow)
                val assistant = settings.getAssistantById(conversation.assistantId) ?: settings.getCurrentAssistant()
                val model = settings.findModelById(
                    conversation.chatModelId ?: assistant.chatModelId ?: settings.chatModelId
                ) ?: return ChatService.RerunToolResult.Failure("no chat model selected")

                val tools = host.conversationTools(
                    assistant = assistant,
                    conversationId = conversationId,
                    conversation = conversation,
                    model = model,
                    settings = settings,
                    enableWebSearchTools = assistant.enableWebSearch,
                    validateMcpNames = false,
                )
                val tool = tools.firstOrNull { it.name == toolPart.toolName }
                    ?: return ChatService.RerunToolResult.Failure("tool '${toolPart.toolName}' is not available")

                toolPart to tool
            }

            val startedAt = System.currentTimeMillis()
            // Phase 8.6 - stamp executionStartedAt BEFORE the tool runs, matching the
            // main loop's mark-then-execute contract (GenerationLoop marks the part so a
            // process kill or user stop mid-execute leaves a detectable breadcrumb, and
            // cancelToolByUser's 8.1 check needs the marker set). The post-execute
            // replacer below re-applies the same timestamp together with the output.
            host.mutexFor(conversationId).withLock {
                if (host.sessionOf(conversationId) != null) {
                    host.updateConversationState(conversationId) { current ->
                        replaceToolCallPart(current, toolCallId) { part ->
                            part.copy(executionStartedAt = startedAt)
                        }
                    }
                }
            }
            val rerunTimeoutMs = rerunTimeoutMsFor(toolPart.toolName)
            val output = try {
                withTimeoutOrNull(rerunTimeoutMs) {
                    // He tapped Re-run on a press he had approved: the press may land on the
                    // same Send / Pay / Delete control again without a second card.
                    val approvedTarget = me.rerere.rikkahub.data.ai.tools.SensitiveTargets.of(toolPart)
                    kotlinx.coroutines.withContext(
                        me.rerere.rikkahub.data.ai.tools.ToolCallScope(
                            toolCallId,
                            approvedTarget = approvedTarget,
                            pressCautious = approvedTarget?.kind?.cautious == true,
                        ),
                    ) { tool.execute(toolPart.inputAsJson()) }
                }
                    ?: return ChatService.RerunToolResult.Failure("timed out after ${rerunTimeoutMs / 1000}s")
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                Log.w(TAG, "rerunTool: tool=${toolPart.toolName} threw", t)
                return ChatService.RerunToolResult.Failure("${t::class.simpleName}: ${t.message.orEmpty()}".take(500))
            }

            // Apply against the LATEST state, not the pre-execute snapshot captured above -
            // sendMessage/handleToolApproval etc. can mutate the conversation during the
            // up-to-60s tool.execute() call. updateConversationState's atomic
            // StateFlow.update re-applies replaceToolCallPart against whatever is current
            // at write time, so a concurrent write in the meantime isn't silently reverted
            // the way overwriting with this function's stale `conversation` snapshot would.
            var applied = false
            val toolReplacer: (UIMessagePart.Tool) -> UIMessagePart.Tool = {
                applied = true
                it.copy(output = output, executionStartedAt = startedAt)
            }
            val sessionStillTracked = host.mutexFor(conversationId).withLock {
                if (host.sessionOf(conversationId) == null) return@withLock false
                host.updateConversationState(conversationId) { current ->
                    replaceToolCallPart(current, toolCallId, toolReplacer)
                }
                true
            }
            if (sessionStillTracked) {
                if (!applied) {
                    return ChatService.RerunToolResult.Failure("tool call not found")
                }
                // Re-resolve the session rather than reading through `session` pinned at
                // the top of this function: updateConversationState() above applied the
                // update to whatever session is CURRENTLY in the map, which can be a
                // different object than `session` if dropSession() replaced it
                // mid-execute. Saving the old object's state here would silently revert
                // the update just made. Saved as settled: while this re-run holds the job slot a
                // live save would mark the chat's last reply "interrupted" on disk.
                host.saveSettledState(conversationId)
            } else {
                // The session is gone despite the pin above (e.g. an explicit
                // dropSession() elsewhere ignores refcount). updateConversationState
                // would silently recreate a blank one and drop this result into it, so
                // instead apply straight to the repository-loaded conversation and
                // persist it there - mirrors renameConversation's sync-memory-then-persist
                // rule - so a completed re-run is never discarded.
                val stored = host.conversationRepo.getConversationById(conversationId)
                    ?: return ChatService.RerunToolResult.Failure("conversation no longer exists")
                val updated = replaceToolCallPart(stored, toolCallId, toolReplacer)
                if (!applied) {
                    return ChatService.RerunToolResult.Failure("tool call not found")
                }
                host.saveConversation(conversationId, updated)
            }
            return ChatService.RerunToolResult.Success
        } finally {
            session.release()
        }
    }

    // ---- 检查无效消息 ----

    internal suspend fun checkInvalidMessages(conversationId: Uuid) {
        val conversation = host.getConversationFlow(conversationId).value
        var messagesNodes = conversation.messageNodes

        // Close unresolved Auto/Pending tools left by a killed process, but keep the assistant
        // message itself. Removing the whole node here made the recovered tool call disappear as
        // soon as the user sent a follow-up message, and the next request then appeared to have
        // no trace of the interrupted turn. The repair is scoped to UNRESUMABLE
        // tools only - flipping an unexecuted Approved tool to Denied here voided the user's
        // approval whenever the same message also held a never-ran Auto tool. Approved/Denied/
        // Answered tools remain resumable and are handled by GenerationLoop's normal replay path.
        // A never-run call parked beside an answered approval is not orphaned: the resume
        // runs it (see closeOrphanedTools).
        val lastIndex = messagesNodes.lastIndex
        messagesNodes = messagesNodes.mapIndexed { index, node ->
            val currentMessage = node.currentMessage
            val repairedMessage = currentMessage.closeOrphanedTools(isLastMessage = index == lastIndex)
            if (repairedMessage === currentMessage) {
                node
            } else {
                node.copy(
                    messages = node.messages.map { message ->
                        if (message.id == currentMessage.id) repairedMessage else message
                    }
                )
            }
        }

        // 更新index
        messagesNodes = messagesNodes.map { node ->
            if (node.messages.isNotEmpty() && node.selectIndex !in node.messages.indices) {
                node.copy(selectIndex = 0)
            } else {
                node
            }
        }

        // 移除无效消息
        messagesNodes = messagesNodes.filter { it.messages.isNotEmpty() }

        if (messagesNodes != conversation.messageNodes) {
            host.clearCompactionIfPrefixChanged(
                conversationId,
                before = conversation.messageNodes,
                after = messagesNodes,
                reason = "invalid message repair",
            )
            // Persist the repair before the model request starts. If the process is killed again
            // during the continuation, the historical tool call remains visible and replayable.
            host.saveConversation(conversationId, conversation.copy(messageNodes = messagesNodes))
        }
    }

    internal fun cancelToolByUser(tool: UIMessagePart.Tool): UIMessagePart.Tool =
        cancelledToolByUser(tool)

    /**
     * Phase 8.3 - boot sweep over conversations whose newest node carries a Pending tool part
     * (found by query: newest node + pending marker). A newest reply still waiting for his
     * answer is left as it is: the card stays until his tap answers it or Stop closes it, and in
     * a 1:1 chat later messages queue behind it meanwhile. Otherwise the never-started calls left
     * by a killed process are closed.
     * Best-effort: a slow sweep must never block app start.
     */
    suspend fun repairOrphanedPendingToolsOnBoot() {
        runCatching {
            val pendingIds = host.conversationRepo.getConversationIdsWithPendingTool()
            for (rawId in pendingIds) {
                val conversationId = runCatching { Uuid.parse(rawId) }
                    .onFailure { Log.w(TAG, "pending-tool repair: bad id $rawId") }
                    .getOrNull() ?: continue
                // A conversation with a session in THIS process is in use: its pending approval is
                // live (a card on screen, or a Telegram keyboard waiting for a tap). This sweep runs
                // at the first foreground, possibly long after start, and used to cancel those.
                if (host.sessionOf(conversationId) != null) continue
                host.getOrCreateSession(conversationId)
                host.ensureHydrated(conversationId)
                // A call waiting for his answer survives the restart, with the rest of its reply:
                // his tap (app, shade, Telegram) answers it and the turn goes on, or Stop closes it.
                // Until then, in a 1:1 chat, every later message (his, Telegram's, a scheduled
                // job's) waits in the queue behind the card. It used to be cancelled here in his
                // name, and a later tap did nothing.
                val waits = host.getConversationFlow(conversationId).value.currentMessages.lastOrNull()
                    ?.parts?.any { it is UIMessagePart.Tool && it.isPending } == true
                if (!waits) finishInterruptedPendingTools(conversationId)
                // Do not pin every repaired conversation for the process lifetime: the session
                // this sweep created is evicted again right after.
                host.removeSession(conversationId)
            }
        }.onFailure { Log.w(TAG, "repairOrphanedPendingToolsOnBoot failed", it) }
    }

    /**
     * Close Approved-but-never-executed tools on the newest node right
     * before a new user message is appended: once appended they are no longer the "last
     * message", the GenerationLoop resume path can never run them, and every provider's
     * content converter drops unexecuted Tool parts from the wire — an invisible ghost of
     * a user-approved action. Flip them to the interrupted envelope so the model sees a
     * deterministic outcome and the user can re-request.
     */
    internal suspend fun closeStaleApprovedToolsBeforeSend(conversationId: Uuid) {
        val currentConversation = host.getConversationFlow(conversationId).value
        val lastNode = currentConversation.messageNodes.lastOrNull() ?: return
        val lastMessage = lastNode.currentMessage
        val updatedMessage = lastMessage.closeStaleApprovedTools() ?: return
        val updatedConversation = currentConversation.copy(
            messageNodes = currentConversation.messageNodes.dropLast(1) + lastNode.copy(
                messages = lastNode.messages.map { message ->
                    if (message.id == lastMessage.id) updatedMessage else message
                }
            )
        )
        host.saveConversation(conversationId, updatedConversation)
    }

    internal suspend fun finishInterruptedPendingTools(conversationId: Uuid) {
        val currentConversation = host.getConversationFlow(conversationId).value
        val lastNode = currentConversation.messageNodes.lastOrNull() ?: return
        val lastMessage = lastNode.currentMessage
        // Scope matches the sweep's intent (close Auto/Pending); an
        // unexecuted Approved tool stays so the resume path can still run it.
        val updatedMessage = lastMessage.finishUnresumableTools(::cancelToolByUser)
        if (updatedMessage == lastMessage) {
            return
        }

        // The newest user send can interrupt only the latest generation. Keep every older
        // node byte-for-byte intact so historical pending/failed tool records are not
        // rewritten as if the user cancelled them now.
        val updatedConversation = currentConversation.copy(
            messageNodes = currentConversation.messageNodes.dropLast(1) + lastNode.copy(
                messages = lastNode.messages.map { message ->
                    if (message.id == lastMessage.id) updatedMessage else message
                }
            )
        )
        host.saveConversation(conversationId, updatedConversation)
    }


    /**
     * The Pending-tool repair behind [stopGeneration], extracted so it can
     * run under NonCancellable: a caller-scope cancellation must not skip it and leave the
     * conversation wedged on a stale Pending tool.
     */
    internal suspend fun repairPendingTools(conversationId: Uuid) {
        val convMutex = host.mutexFor(conversationId)
        convMutex.withLock {
            // Hydrate from disk so we mark Pending tools cancelled even when the user
            // hits /stop after a process restart (sessions map is empty post-restart;
            // the old code returned early on the !sessions[id]?.getJob() check, leaving
            // the persisted Pending tool stranded forever).
            host.ensureHydrated(conversationId)

            val currentConversation = host.getConversationFlow(conversationId).value
            // Walk EVERY node, not just the last — Pending tools can appear on a non-last
            // node after branching / regenerate. finishPendingTools is now scoped to
            // tools that are NOT already in a terminal state, so a hardline-blocked
            // Denied tool keeps its original reason rather than being relabeled as
            // "cancelled by user".
            var changed = false
            val updatedNodes = currentConversation.messageNodes.map { node ->
                node.copy(
                    messages = node.messages.map { msg ->
                        val updated = msg.finishPendingTools(::cancelToolByUser)
                        if (updated !== msg) changed = true
                        updated
                    }
                )
            }
            if (!changed) return@withLock

            val updatedConversation = currentConversation.copy(messageNodes = updatedNodes)
            host.saveConversation(conversationId, updatedConversation)
        }
    }

}

/**
 * A scheduled run that cannot park for approval only SEES the tools it may run unattended,
 * plus tool_search and any tool granted for its resumed run. Offering the rest made the model
 * call them, get refused and pay for the round ("N blocked"). A sealed run (it reads his
 * personal data through a pin) sees only what it may run sealed, whatever its ask policy.
 */
internal fun keepUnattendedRunnable(conversationId: Uuid, tools: List<Tool>): List<Tool> {
    val headless = me.rerere.rikkahub.data.ai.tools.HeadlessConversations
    if (headless.isSealed(conversationId)) {
        val pinned = headless.pinnedCalls(conversationId).map { it.substringBefore("::") }.toSet()
        return tools.filter { tool ->
            me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults.allowedInSealedRun(tool.name) ||
                headless.toolNameGranted(conversationId, tool.name) ||
                tool.name in pinned
        }
    }
    if (!me.rerere.rikkahub.data.ai.tools.HeadlessConversations.isUnattendedOnly(conversationId)) return tools
    return unattendedRunnable(
        tools,
        me.rerere.rikkahub.data.ai.tools.HeadlessConversations.grantedToolNames(conversationId) +
            me.rerere.rikkahub.data.ai.tools.HeadlessConversations.inheritedToolNames(conversationId) +
            // RT-T: a helper armed with its chat's grants keeps its shell; each command is decided
            // when it runs (HelperShell).
            listOf(me.rerere.rikkahub.subagent.HelperShell.TOOL).filter { me.rerere.rikkahub.subagent.HelperShell.offered(conversationId, it) },
    )
}

internal fun unattendedRunnable(tools: List<Tool>, granted: Set<String>): List<Tool> =
    tools.filter { tool ->
        me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults.allowedUnattended(tool.name) ||
            tool.name == me.rerere.rikkahub.data.ai.tools.TOOL_SEARCH_NAME ||
            tool.name in granted
    }
