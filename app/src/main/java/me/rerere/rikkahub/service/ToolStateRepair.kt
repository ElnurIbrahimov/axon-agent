package me.rerere.rikkahub.service

import kotlinx.datetime.toLocalDateTime
import kotlinx.coroutines.flow.map
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.canResumeToolExecution
import me.rerere.ai.ui.finishToolsWhere
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.updateRoomMessage
import java.time.Instant
import kotlin.uuid.Uuid

/**
 * [conversation] with its last reply marked stopped by the owner, when that reply belongs to the
 * turn that was stopped: written by it ([turnInputIds] does not hold it) or continued by it
 * ([continueReplyId]). An earlier turn's answer, or a reply that already has a stop reason, is
 * left alone. [replyId]: the turn's reply when known (a room's regenerate writes mid-chat, and a
 * late report can follow a reply); else the chat's last message.
 */
internal fun withStopMark(conversation: Conversation, turnInputIds: Set<Uuid>, continueReplyId: Uuid?, replyId: Uuid? = null): Conversation {
    val messages = conversation.currentMessages
    val last = replyId?.let { id -> messages.firstOrNull { it.id == id } } ?: messages.lastOrNull() ?: return conversation
    if (last.role != MessageRole.ASSISTANT || last.stopReason != null) return conversation
    if (last.id in turnInputIds && last.id != continueReplyId) return conversation
    return conversation.updateRoomMessage(last.id) { message ->
        message.copy(
            stopReason = me.rerere.rikkahub.data.ai.STOP_REASON_CANCELLED,
            finishedAt = message.finishedAt ?: kotlin.time.Clock.System.now()
                .toLocalDateTime(kotlinx.datetime.TimeZone.currentSystemDefault()),
        )
    }
}

/**
 * Phase 8.1 - a tool stopped by the user is only honestly "cancelled before execution"
 * when execution never started (executionStartedAt is null). Once execution started the
 * tool may have landed a side effect, so it takes the interrupted shape instead - and
 * the Denied approval state blocks the model from silently re-running it.
 */
internal fun cancelledToolByUser(tool: UIMessagePart.Tool): UIMessagePart.Tool {
    if (tool.executionStartedAt != null) return interruptedTool(tool)
    return tool.copy(
        output = listOf(
            UIMessagePart.Text(
                """{"status":"cancelled","error":"Generation cancelled by user before tool execution completed."}"""
            )
        )
    )
}

/** Phase 8.1 - the interrupted + Denied shape shared by recovery and mid-execution stops. */
internal fun interruptedTool(tool: UIMessagePart.Tool): UIMessagePart.Tool {
    return tool.copy(
        output = listOf(
            UIMessagePart.Text(
                """{"status":"interrupted","error":"The previous generation ended before this tool completed. No tool execution was resumed automatically."}"""
            )
        ),
        approvalState = ToolApprovalState.Denied(
            "Previous generation interrupted before tool execution completed",
            source = me.rerere.ai.ui.DenialSource.INTERRUPTED,
        )
    )
}

/**
 * The pre-request repair for one message: tools that cannot resume on their own (never-run
 * Auto, Pending) take the interrupted envelope. Except, in the message the resume continues,
 * a never-started Auto call beside an answered approval: the step parked before running it,
 * and the resume runs it (#107, resumableToolsIncludingUnexecutedAuto). Closing it here
 * stamped the search beside an approved web_extract "interrupted" on every Allow.
 */
internal fun UIMessage.closeOrphanedTools(isLastMessage: Boolean): UIMessage {
    val resuming = isLastMessage && getTools().any { it.canResumeExecution }
    return finishToolsWhere(
        predicate = { tool ->
            !tool.isExecuted && !tool.approvalState.canResumeToolExecution() &&
                !(resuming && tool.approvalState is ToolApprovalState.Auto && tool.executionStartedAt == null)
        },
        transform = ::interruptedTool,
    )
}

/**
 * Flips Approved-but-never-executed tools to the interrupted envelope;
 * returns null when nothing is stale. Pure - unit-tested. (Approved + started-but-unfinished
 * is included: its outcome is unknown, and the same ghost problem applies.)
 */
internal fun UIMessage.closeStaleApprovedTools(): UIMessage? {
    val hasStale = getTools().any { tool ->
        !tool.isExecuted && tool.approvalState is ToolApprovalState.Approved
    }
    if (!hasStale) return null
    return copy(
        parts = parts.map { part ->
            if (part is UIMessagePart.Tool && !part.isExecuted &&
                part.approvalState is ToolApprovalState.Approved
            ) {
                interruptedTool(part)
            } else {
                part
            }
        }
    )
}

/**
 * May a conversation row loaded from the DB replace the in-memory
 * session state? Not while a generation is live (the row is a stale snapshot of the same
 * turn), and not when the in-memory row is newer than the loaded one (a save has not been
 * flushed yet). Extracted so the decision is testable without a constructed ChatService.
 */
/**
 * A new chat (no row on disk yet) this session already set up, or one whose first send is under
 * way: initializing it again must not rebuild it from the current assistant. The web companion's
 * first message sets a new chat's assistant, model and injections before its turn writes anything,
 * and the browser's stream, opened right after, initialized it again.
 */
internal fun newChatSetUp(session: ConversationSession): Boolean =
    session.loaded.value || session.getJob() != null || session.submittingMessage != null ||
        session.messageQueue.state.value.messages.isNotEmpty()

/**
 * The auto-approval decision, extracted so the NO_ALWAYS_ALLOW precedence is
 * testable. Rules, in order:
 *  - ask_user is a question, not a permission gate: only headless runs skip it.
 *  - a headless run has no surface to ask on, so it approves (the gates above it decide
 *    whether the tool is allowed to run at all).
 *  - ASK_EVEN_IN_YOLO members (installing MCP servers or skills: code and instructions that
 *    persist into every later chat) ask every time - no YOLO, no chat grant.
 *  - then YOLO, a per-chat grant, or a stored always-allow grant. YOLO and the chat grant
 *    cover NO_ALWAYS_ALLOW tools too (web_fetch, telegram_send_*, run_js, memory_tool…): the
 *    owner chose "nearly everything runs"; NO_ALWAYS_ALLOW only means no PERMANENT grant, so a
 *    stored always-allow never covers them. Workspace tools are excepted
 *    from BOTH name-scoped grants: their needsApproval is argument-derived (the path, via
 *    pathOutsideWritableRoots), so the argument is the consent moment and a grant earned by one
 *    path must not stand in for another. "Always" for them is routed to a per-workspace
 *    override instead (grantAlwaysScope), and the same hole is closed for the
 *    chat-scope grant, which used to skip this exclusion.
 *  - [yoloTripwire] (YoloTripwire: outside text this turn AND a high-risk call) is the one case
 *    YOLO does not cover; the grants below then decide as they would without YOLO, and the
 *    caller pauses them for the same call.
 */
internal fun shouldAutoApproveTool(
    toolName: String,
    yolo: Boolean,
    headless: Boolean,
    allowListedForChat: Boolean,
    alwaysAllowed: Boolean,
    isWorkspaceTool: Boolean,
    yoloTripwire: Boolean = false,
): Boolean = when {
    toolName == "ask_user" -> headless
    headless -> true
    toolName in me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults.ASK_EVEN_IN_YOLO -> false
    yolo && !yoloTripwire -> true
    !isWorkspaceTool && allowListedForChat -> true
    // A permanent grant never covers a shell tool (see ToolApprovalDefaults.CHAT_SCOPE_ONLY)
    // or a NO_ALWAYS_ALLOW tool; one stored before those rules must not keep approving.
    !isWorkspaceTool && alwaysAllowed &&
        toolName !in me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults.CHAT_SCOPE_ONLY &&
        toolName !in me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults.NO_ALWAYS_ALLOW -> true
    else -> false
}

internal fun shouldApplyLoadedConversation(
    sessionIsGenerating: Boolean,
    liveUpdateAt: Instant,
    loadedUpdateAt: Instant,
    /**
     * True when the live session is still the placeholder built by
     * `Conversation.ofId()` (no messages). Such a session's `updateAt` is Instant.now(), i.e.
     * NEWER than any stored chat, so the timestamp rule alone treated it as an unflushed live
     * edit and discarded the stored conversation: opening a chat from history showed "New Chat"
     * with no messages until something else wrote to the session.
     */
    liveIsPlaceholder: Boolean = false,
): Boolean = !sessionIsGenerating &&
    (liveIsPlaceholder || !liveUpdateAt.isAfter(loadedUpdateAt))

/**
 * Failover re-enters generation with the whole history; a trailing
 * unfinished assistant message would get the new model's answer merged into the failed
 * attempt's partial prefix. A tool-bearing tail can also carry partial text (the post-tool
 * follow-up stream), so the boundary is TEXT, not tools: any non-blank answer text blocks
 * failover, and a text-free tail (tool round, reasoning-only, or empty) allows it. Pure -
 * unit-tested.
 */
internal fun canFailoverFromTail(lastMessage: UIMessage?, mark: me.rerere.rikkahub.data.ai.StepStartMark? = null): Boolean {
    val message = lastMessage ?: return true
    if (message.role != MessageRole.ASSISTANT) return true
    // A tool still awaiting approval is not an unfinished answer:
    // retrying elsewhere would strand the pending call and lose the user's choice.
    if (message.hasPendingToolPart()) return false
    // The only thing that cannot survive a failover is answer text the FAILED step wrote,
    // because the next model's output would be merged into it. Text earlier steps of the same
    // turn wrote ("Let me open Chrome...") is finished and stays; judging the whole message
    // used to block failover in nearly every agent task. Reasoning-only or empty is fine.
    val failedStep = if (mark != null && mark.tailId == message.id) message.parts.drop(mark.partCount) else message.parts
    return failedStep.none { it is UIMessagePart.Text && it.text.isNotBlank() }
}

/** Phase 8.3 - true when this message has a tool part still awaiting user approval. */
internal fun UIMessage.hasPendingToolPart(): Boolean =
    parts.any { it is UIMessagePart.Tool && it.isPending }

/**
 * Serialized form of ToolApprovalState.Pending inside a message_node JSON
 * blob (JsonInstant: compact, encodeDefaults, sealed discriminator "type"). The boot sweep
 * queries with it to find wedged conversations; PendingToolMarkerTest pins it against
 * serializer drift. Historical nodes may contain the marker too - the query only inspects
 * each conversation's newest node.
 */
internal const val PENDING_TOOL_JSON_MARKER = "\"approvalState\":{\"type\":\"pending\"}"
