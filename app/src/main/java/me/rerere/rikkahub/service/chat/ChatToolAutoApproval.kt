package me.rerere.rikkahub.service.chat

import me.rerere.rikkahub.data.preferences.isWorkspaceToolName
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.shouldAutoApproveTool
import kotlin.uuid.Uuid

// Phase S.4: the two approval questions the generation loop asks for every tool call, moved out
// of ChatService.handleMessageComplete as they were.

/**
 * Tools that must never run without a live approval channel (per-call-consent NO_ALWAYS_ALLOW +
 * the UNATTENDED_FORBIDDEN tier — shell/remote, automation authoring, device control, secrets)
 * are hard-blocked in headless runs: cron / sub-agent / skill-test / external-automation all flow
 * through here.
 */
internal fun ChatService.isHeadlessPerCallConsentBlock(conversationId: Uuid, toolName: String, argsJson: String): Boolean =
    headlessPerCallConsentBlock(conversationId, toolName, argsJson) { getConversationFlow(conversationId).value.currentMessages }

/**
 * The headless block itself (see [isHeadlessPerCallConsentBlock]). A sealed run (a job that reads
 * his personal data through a pin) allows only [ToolApprovalDefaults.allowedInSealedRun], its
 * pinned reads and its exact pins: what it read must not leave the phone.
 */
internal fun headlessPerCallConsentBlock(
    conversationId: Uuid,
    toolName: String,
    argsJson: String,
    /** The chat's messages, read only for a helper's shell call (RT-T). */
    messages: () -> List<me.rerere.ai.ui.UIMessage> = { emptyList() },
): Boolean =
    if (me.rerere.rikkahub.data.ai.tools.HeadlessConversations.isSealed(conversationId)) {
        !me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults.allowedInSealedRun(toolName) &&
            !me.rerere.rikkahub.data.ai.tools.HeadlessConversations.toolNameGranted(conversationId, toolName) &&
            me.rerere.rikkahub.data.ai.canonicalToolSignature(toolName, argsJson) !in
            me.rerere.rikkahub.data.ai.tools.HeadlessConversations.pinnedCalls(conversationId)
    } else {
        unsealedHeadlessBlock(conversationId, toolName, argsJson, messages)
    }

/**
 * Only he can make a call that is his alone ([me.rerere.rikkahub.data.ai.tools.requiresPresence],
 * decided on the whole call: email, SMS, notifications, contacts, call log, his screen, a field,
 * a decrypted secret, where he is, his calendar, a file in his shared storage, his clipboard). In a
 * turn he is not present for (another person's Telegram chat, a group, a room bridged to someone
 * else's chat, a turn the app wrote, a sub-agent's report into such a chat, an unattended run: not
 * [isInteractiveCaller]) such a call is refused at once with not_present.
 * A scheduled job's read pin is checked first, so its sealed run reads as before. His own
 * automation's unattended run (a run HeadlessConversations.mark set up: a job, RUN_JOB, RUN_TASK,
 * a Forge draft, a skill test; never a sub-agent child, and a workflow never reaches it) keeps the
 * unattended tier for the reads no pin covers, so the daily brief still reads his calendar.
 */
internal fun personalReadRefused(
    conversationId: Uuid,
    toolName: String,
    argsJson: String,
    /** C review m7: whether the chat's own workspace shows his Download folder (default: any, fail closed). */
    downloadMounted: () -> Boolean = me.rerere.rikkahub.data.ai.tools.ShellRisk.workspaceDownloadMounted,
): Boolean {
    if (!me.rerere.rikkahub.data.ai.tools.requiresPresence(toolName, argsJson, downloadMounted)) return false
    if (me.rerere.rikkahub.data.ai.tools.HeadlessConversations.toolNameGranted(conversationId, toolName)) return false
    val turn = me.rerere.rikkahub.data.ai.tools.ToolInvocationContext(
        callerConversationId = conversationId.toString(),
        isHeadless = me.rerere.rikkahub.data.ai.tools.HeadlessConversations.isHeadless(conversationId),
        isOwnerChannel = me.rerere.rikkahub.data.ai.tools.HeadlessConversations.isOwnerChannel(conversationId),
    )
    if (me.rerere.rikkahub.data.ai.mcp.control.isInteractiveCaller(turn)) return false
    val pinnable = toolName in me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults.PIN_READ_TOOLS
    val ownAutomation = me.rerere.rikkahub.data.ai.tools.HeadlessConversations.shouldAutoApprove(conversationId) &&
        !me.rerere.rikkahub.subagent.SubAgentChildren.isChild(conversationId)
    return pinnable || !ownAutomation
}

/**
 * Wave 1, B1 ruling: in a turn he is not present for (not [isInteractiveCaller]: a turn the app
 * wrote, such as the standup, Termux Continue or a sub-agent's report), every Termux shell and ssh
 * call ([me.rerere.rikkahub.data.ai.tools.PARKS_WHEN_AWAY]) parks with a card, past YOLO and every
 * grant; he approves it from the notification or Telegram. What a shell touches can't be read
 * from its text (variables, python -c, termux-api), so nothing decides for him. An unattended run
 * (a job, a workflow) keeps its own tier, and someone else's turn is refused before this.
 */
internal fun shellParksWhenAway(conversationId: Uuid, toolName: String): Boolean {
    if (toolName !in me.rerere.rikkahub.data.ai.tools.PARKS_WHEN_AWAY) return false
    if (me.rerere.rikkahub.data.ai.tools.HeadlessConversations.shouldAutoApprove(conversationId)) return false
    val turn = me.rerere.rikkahub.data.ai.tools.ToolInvocationContext(
        callerConversationId = conversationId.toString(),
        isHeadless = me.rerere.rikkahub.data.ai.tools.HeadlessConversations.isHeadless(conversationId),
        isOwnerChannel = me.rerere.rikkahub.data.ai.tools.HeadlessConversations.isOwnerChannel(conversationId),
    )
    return !me.rerere.rikkahub.data.ai.mcp.control.isInteractiveCaller(turn)
}

/**
 * Z1-A minor: a tool of an MCP server on his own network ([lanPrefixes]: McpEndpointPolicy.
 * privateMcpToolPrefixes) is presence-gated like web_fetch to My servers: refused not_present in a
 * turn he is not in (an app-written turn, an unattended run), where his network stays out of reach.
 */
internal fun lanMcpRefused(conversationId: Uuid, toolName: String, lanPrefixes: Set<String>): Boolean {
    if (lanPrefixes.none { toolName.startsWith(it) }) return false
    val turn = me.rerere.rikkahub.data.ai.tools.ToolInvocationContext(
        callerConversationId = conversationId.toString(),
        isHeadless = me.rerere.rikkahub.data.ai.tools.HeadlessConversations.isHeadless(conversationId),
        isOwnerChannel = me.rerere.rikkahub.data.ai.tools.HeadlessConversations.isOwnerChannel(conversationId),
    )
    return !me.rerere.rikkahub.data.ai.mcp.control.isInteractiveCaller(turn)
}

/**
 * C1: his live "Allow <host> for this task" for [host], when it may apply: only in a turn he is
 * in. Never in someone else's turn ([othersTurn]), an unattended run (a job, a workflow, a
 * sub-agent, RUN_TASK: HeadlessConversations.mark) or a turn the app wrote (inAppTurn).
 */
internal fun hostGrantLive(conversationId: Uuid, othersTurn: Boolean, host: String): me.rerere.rikkahub.data.ai.tools.ToolApprovalAllowList.HostGrant? =
    if (othersTurn ||
        me.rerere.rikkahub.data.ai.tools.HeadlessConversations.shouldAutoApprove(conversationId) ||
        me.rerere.rikkahub.data.ai.tools.HeadlessConversations.inAppTurn(conversationId)
    ) {
        null
    } else {
        me.rerere.rikkahub.data.ai.tools.ToolApprovalAllowList.hostGrant(conversationId, host)
    }

private fun unsealedHeadlessBlock(
    conversationId: Uuid,
    toolName: String,
    argsJson: String,
    messages: () -> List<me.rerere.ai.ui.UIMessage>,
): Boolean =
    me.rerere.rikkahub.data.ai.tools.HeadlessConversations
        .shouldAutoApprove(conversationId) &&
        !me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults
            .allowedUnattended(toolName) &&
        // An approval granted from a parked cron run's
        // notification covers exactly this conversation + tool for one run.
        // And only for the arguments the user saw: the
        // resume is a fresh model turn and may call the same tool with a
        // different command/path/recipient. A job's exact pins are granted the same way.
        !me.rerere.rikkahub.data.ai.tools.HeadlessConversations
            .toolGranted(conversationId, toolName, argsJson) &&
        // A job's pinned read: that tool, with any arguments, in this run.
        !me.rerere.rikkahub.data.ai.tools.HeadlessConversations
            .toolNameGranted(conversationId, toolName) &&
        // A sub-agent's read-only web tools, inherited from the live chat
        // that dispatched it (SubAgentEngine).
        toolName !in me.rerere.rikkahub.data.ai.tools.HeadlessConversations
            .inheritedToolNames(conversationId) &&
        // RT-T: a helper's shell, armed with its chat's grants: the tool itself runs only what
        // those grants cover and answers a refusal line for anything else (HelperShell). A call
        // the loop would ask for whatever any grant says (a start-up or client-config write) stays
        // blocked: a helper cannot ask, and it must never park (B7 fix round).
        !(
            me.rerere.rikkahub.subagent.HelperShell.offered(conversationId, toolName) &&
                !me.rerere.rikkahub.subagent.HelperShell.loopWouldAsk(argsJson, messages())
            )

/**
 * Whether a call that asks runs without a card; [shouldAutoApproveTool] holds the order.
 *
 * YOLO mode (Settings → Tool approvals, or the composer switch): every tool
 * auto-approves except ToolApprovalDefaults.ASK_EVEN_IN_YOLO (installing an MCP server
 * or a skill, and the four Telegram tools that decide who counts as the owner). User
 * opted into this. A turn the web companion started is treated as YOLO off.
 * [yoloTripwire] is YOLO's one question: a high-risk call after outside text came in
 * this turn (YoloTripwire). GenerationLoop never asks here for a start-up, client-config
 * or prompt-file write, or a tap on a button such as Send, Pay or Delete: those ask even
 * under YOLO. HARDLINE still blocks rm -rf / et al — that check runs BEFORE
 * auto-approval in GenerationLoop, so YOLO can't smuggle one through.
 *
 * A headless run (a job, a sub-agent, a skill test) approves here because there is no one
 * to ask; whether the tool may run there at all was decided before, by
 * [isHeadlessPerCallConsentBlock] (ToolApprovalDefaults.allowedUnattended and the run's
 * own grants).
 *
 * Otherwise a grant: "Allow for this chat" (in memory, per conversation; for a shell
 * tool it lasts one task, ToolApprovalDefaults.TASK_SCOPED_GRANTS) or "Always Allow"
 * (stored, app-wide; never for a CHAT_SCOPE_ONLY or NO_ALWAYS_ALLOW tool, and a screen
 * read gets an 8-hour grant for the app on screen instead). [chatGrantSuspended] pauses
 * the chat grant and a stored Always grant. Neither covers a workspace tool or an
 * ARGUMENT_SCOPED one: their arguments decide (a workspace has its own setting). The
 * Once-grant lives in the message itself as ToolApprovalState.Approved, so it's already
 * handled by the regular Pending → Approved transition.
 *
 * ask_user is a human-input request, NOT a permission gate. It must pause
 * for the user whenever there's a surface to ask on (the in-app question card
 * or the Telegram clarify flow), so it ignores YOLO and the allow-lists —
 * otherwise it auto-executes its placeholder body and returns
 * ask_user_unavailable. In a headless run (cron / sub-agent) there's nobody to
 * answer, so it still auto-approves there and falls through to that graceful
 * envelope instead of hanging the turn.
 */
internal suspend fun ChatService.isToolAutoApproved(
    conversationId: Uuid,
    toolName: String,
    chatGrantSuspended: Boolean,
    yoloTripwire: Boolean = false,
): Boolean {
    val scoped = me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults.isScopedScreenTool(toolName)
    // Screen-read tools have no global always-allow: only an 8h grant for the app currently on
    // screen passes, so switching apps re-prompts (and a hostile turn cannot keep reading every
    // app the user opens).
    val foreground = if (scoped) me.rerere.rikkahub.data.ai.tools.local.AccessibilityServiceHandle.currentForegroundPackage() else null
    suspend fun decide(alwaysAllowed: Boolean) = shouldAutoApproveTool(
        toolName = toolName,
        // YOLO is his switch on the phone: a turn the web companion started asks as without it.
        yolo = toolApprovalPreferences.currentYolo() && !WebCompanionTurns.isWebTurn(conversationId),
        // Outside text this turn and a high-risk call: YOLO asks this once (YoloTripwire).
        yoloTripwire = yoloTripwire,
        headless = me.rerere.rikkahub.data.ai.tools.HeadlessConversations
            .shouldAutoApprove(conversationId),
        // A flagged shell call, or one proposed after outside text came in, asks
        // even under a task grant.
        allowListedForChat = !chatGrantSuspended &&
            me.rerere.rikkahub.data.ai.tools.ToolApprovalAllowList.isAllowedForChat(conversationId, toolName),
        alwaysAllowed = alwaysAllowed,
        isWorkspaceTool = isWorkspaceToolName(toolName) ||
            toolName in me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults.ARGUMENT_SCOPED,
    )
    val alwaysAllowed = if (scoped) {
        // A screenshot is never covered by the app grant: its pixels hold every window.
        me.rerere.rikkahub.data.ai.tools.ScreenReadGrants.appGrantApproves(toolName, foreground, toolApprovalPreferences.currentScreenPackageGrants())
    } else {
        // A paused grant (outside text this turn) pauses an Always grant too.
        !chatGrantSuspended && toolApprovalPreferences.hasAlwaysGrant(toolName)
    }
    val approved = decide(alwaysAllowed)
    // T9: a read the app grant alone approved reads that app's window only (ScreenReadGrants).
    if (scoped) {
        val byGrant = me.rerere.rikkahub.data.ai.tools.ScreenReadGrants.approvedByGrant(approved, decide(false))
        me.rerere.rikkahub.data.ai.tools.ScreenReadGrants.record(conversationId.toString(), toolName, foreground.takeIf { byGrant })
    }
    return approved
}
