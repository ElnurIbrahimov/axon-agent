package me.rerere.rikkahub.service

import kotlinx.coroutines.flow.first

import android.util.Log
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.telegram.TelegramCallbackQuery
import me.rerere.rikkahub.data.telegram.TelegramHtmlRenderer
import me.rerere.rikkahub.data.telegram.TelegramIncomingMessage
import me.rerere.rikkahub.service.TelegramBotService.Companion.ApprovalPromptRegistry
import me.rerere.rikkahub.service.TelegramBotService.Companion.BUILT_IN_COMMANDS
import me.rerere.rikkahub.service.TelegramBotService.Companion.DOCTOR_FIX_CB_PREFIX
import me.rerere.rikkahub.service.TelegramBotService.Companion.DOCTOR_FIX_CANCEL_CB_PREFIX
import me.rerere.rikkahub.service.TelegramBotService.Companion.DOCTOR_FIX_CONFIRM_CB_PREFIX
import me.rerere.rikkahub.service.TelegramBotService.Companion.MAX_CHARS
import me.rerere.rikkahub.service.TelegramBotService.Companion.PARSE_MODE_HTML
import me.rerere.rikkahub.service.TelegramBotService.Companion.SlashCommandLog
import me.rerere.rikkahub.service.TelegramBotService.Companion.TAG
import me.rerere.rikkahub.service.TelegramBotService.Companion.isRunning
import kotlin.uuid.Uuid
import me.rerere.rikkahub.data.model.withAssistantModel

/**
 * Built-in slash-command handlers + the per-turn helpers (auto-cancel, image rescue,
 * approval-keyboard cleanup, etc.) that pair with them. Implemented as extension functions
 * on TelegramBotService so they can read the service's DI-injected dependencies and
 * shared state (chatMutexes, turnJobs, ApprovalPromptRegistry, ...) without a wrapper
 * class — TelegramBotService stays the one orchestrator, and these extensions just live
 * in a separate physical file to keep that orchestrator focused on lifecycle + the
 * poll-loop / LLM-turn pipeline.
 *
 * Companion-object members of TelegramBotService (TAG, BUILT_IN_COMMANDS, MAX_CHARS,
 * PARSE_MODE_HTML, SlashCommandLog, ApprovalPromptRegistry, isRunning,
 * DOCTOR_FIX_CB_PREFIX) are accessed via `TelegramBotService.X` — slightly noisier than
 * the bare references the in-class versions used, but explicit and correct from outside.
 */

/**
 * Built-ins any whitelisted chat may use: a greeting, help, a fresh conversation and stopping its
 * own turn. Every other built-in, one added later included, is his alone (his decision,
 * 2026-12-03): it shows or changes his phone, his assistant, his rooms or his approvals.
 */
internal val OPEN_BUILT_INS: Set<String> = setOf("/start", "/help", "/?", "/new", "/reset", "/clear", "/stop", "/cancel")

/** How a built-in, a button or an answer only he may use is answered in someone else's chat. */
internal const val ONLY_OWNER_MAY_USE = "Only the owner can use this."

/** True when [fromChatId] is not his own private chat with the bot; with no owner chat set, no chat is. */
internal fun notOwnerChat(fromChatId: Long, ownerChatId: Long?): Boolean = ownerChatId == null || fromChatId != ownerChatId

/** Whether built-in [cmd] is refused for [fromChatId]: anything outside [OPEN_BUILT_INS] from a chat that is not his. */
internal fun builtInRefused(cmd: String, fromChatId: Long, ownerChatId: Long?): Boolean =
    cmd !in OPEN_BUILT_INS && notOwnerChat(fromChatId, ownerChatId)

/** A command's word (lower case, without the "@botname" Telegram appends in groups) and the rest of its line. */
internal fun commandAndArgument(text: String): Pair<String, String> {
    val withoutMention = text.trim().replace(Regex("@\\w+"), "").trim()
    val tokens = withoutMention.split(Regex("\\s+"), limit = 2)
    return tokens[0].lowercase() to tokens.getOrNull(1)?.trim().orEmpty()
}

/** Whether [text] is a command that ends what the chat was busy with: /stop, /new, or a /room that names one. */
internal fun endsRunningTurn(text: String): Boolean {
    val (command, argument) = commandAndArgument(text)
    return when (command) {
        "/stop", "/cancel", "/new", "/reset", "/clear" -> true
        "/room" -> argument.isNotEmpty()
        else -> false
    }
}

/**
 * Dispatch a built-in slash command. Returns true when the message was handled by the
 * app (no LLM round-trip), false if the command is unknown and should fall through to
 * the LLM. Built-in commands NEVER spend tokens. Outside his own chat only [OPEN_BUILT_INS]
 * run; any other built-in is answered [ONLY_OWNER_MAY_USE] and nothing runs.
 */
internal suspend fun TelegramBotService.handleBuiltInCommand(
    cfg: me.rerere.rikkahub.data.telegram.TelegramBotConfig,
    m: TelegramIncomingMessage,
): Boolean {
    val (cmd, arg) = commandAndArgument(m.text)
    val fromOwner = !notOwnerChat(m.chatId, cfg.ownerChatId())

    // Each built-in as an action, run below only when this chat may use it.
    val action: (suspend () -> Unit)? = when (cmd) {
        "/start" -> suspend { sendStart(m.chatId, forOwner = fromOwner) }
        "/help", "/?" -> suspend { sendHelp(m.chatId, forOwner = fromOwner) }
        // Only what was held before this command is dropped (the pieces it came after).
        "/new", "/reset", "/clear" -> suspend { handleResetCommand(m.chatId, forOwner = fromOwner, heldBefore = m.updateId, command = cmd) }
        "/room" -> suspend { handleRoomCommand(m.chatId, arg, heldBefore = m.updateId, command = cmd) { takeBackTurnEnder(m) } }
        "/stop", "/cancel" -> suspend { handleStopCommand(m.chatId, heldBefore = m.updateId, command = cmd) }
        "/status" -> suspend { handleStatusCommand(m.chatId) }
        "/model" -> suspend { handleModelCommand(m.chatId, arg) }
        "/ratelimit" -> suspend { handleRateLimitCommand(m.chatId, arg) }
        "/doctor" -> suspend { handleDoctorCommand(m.chatId) }
        "/stream" -> suspend { handleStreamCommand(m.chatId, arg) }
        // P9d - the phone from here: its screen, what runs, pause / resume, waiting approvals.
        "/screen" -> suspend { handleScreenCommand(m.chatId) }
        "/runs" -> suspend { handleRunsCommand(m.chatId) }
        "/pause" -> suspend { handlePauseCommand(m.chatId, pause = true) }
        "/resume" -> suspend { handlePauseCommand(m.chatId, pause = false) }
        "/pending" -> suspend { handlePendingCommand(m.chatId) }
        else -> null
    }
    if (action == null) return false
    if (builtInRefused(cmd, m.chatId, cfg.ownerChatId())) {
        try { client.sendMessage(m.chatId, ownerOnlyText(ONLY_OWNER_MAY_USE, cfg.ownerChatId())) } catch (_: Throwable) {}
        return true
    }
    action()
    // Record so the next inbound user message includes this command in the LLM
    // context preamble. The model needs to know /model X switched its identity, /new
    // wiped its history, etc.
    val display = if (arg.isBlank()) cmd else "$cmd $arg"
    SlashCommandLog.record(m.chatId, display)
    return true
}

/**
 * The assistant that answers in a bot chat: the one its conversation was started with, else the
 * bot's configured assistant, else the app's current one. The commands used to read the app's
 * current assistant, so /status, /model and /ratelimit described and changed an assistant the
 * chat was not talking to.
 */
internal fun telegramAssistantFor(
    settings: me.rerere.rikkahub.data.datastore.Settings,
    conversationAssistant: kotlin.uuid.Uuid?,
    configuredAssistant: kotlin.uuid.Uuid?,
): me.rerere.rikkahub.data.model.Assistant =
    settings.assistants.firstOrNull { it.id == conversationAssistant }
        ?: settings.assistants.firstOrNull { it.id == configuredAssistant }
        ?: settings.getCurrentAssistant()

private fun uuidOrNull(raw: String?): kotlin.uuid.Uuid? =
    raw?.let { try { kotlin.uuid.Uuid.parse(it) } catch (_: IllegalArgumentException) { null } }

/** [telegramAssistantFor] for [chatId], read from its bot conversation. */
internal suspend fun TelegramBotService.assistantForChat(
    chatId: Long,
    settings: me.rerere.rikkahub.data.datastore.Settings = settingsStore.settingsFlow.value,
): me.rerere.rikkahub.data.model.Assistant {
    val conversationAssistant = uuidOrNull(chatRepo.getByChatId(chatId)?.conversationId)
        ?.let { conversationRepo.getConversationById(it)?.assistantId }
    return telegramAssistantFor(settings, conversationAssistant, uuidOrNull(cfgSafe()?.assistantId))
}

internal suspend fun TelegramBotService.sendStart(chatId: Long, forOwner: Boolean = true) {
    if (!forOwner) {
        // Someone else: no word about his model, only what this chat may use.
        val msg = """
            👋 Hey - Axon here. Just talk to me normally.

            🆕 /new — start a fresh conversation
            🛑 /stop — cancel the current reply
            ❓ /help — the commands you can use here
        """.trimIndent()
        try { client.sendMessage(chatId, msg) } catch (_: Throwable) {}
        return
    }
    val (modelName, _) = activeModelDisplay(chatId)
    val msg = """
        👋 Hey - RikkaHub agent here, running $modelName.

        Just talk to me normally. Or use one of these:

        🧠 /model — show or switch the chat model
        🆕 /new — start a fresh conversation
        🛑 /stop — cancel the current generation
        📊 /status — show what's running right now
        ⚡ /ratelimit — set the max-output-tokens cap
        ❓ /help — full command reference
    """.trimIndent()
    try { client.sendMessage(chatId, msg) } catch (_: Throwable) {}
}

internal suspend fun TelegramBotService.sendHelp(chatId: Long, forOwner: Boolean = true) {
    // Per-command emoji prefix so the menu reads at a glance instead of as a wall of text.
    val icons = mapOf(
        "start" to "👋",
        "help" to "❓",
        "new" to "🆕",
        "stop" to "🛑",
        "screen" to "📱",
        "runs" to "⚙️",
        "pause" to "⏸",
        "resume" to "▶️",
        "pending" to "☝️",
        "status" to "📊",
        "model" to "🧠",
        "ratelimit" to "⚡",
        "doctor" to "🩺",
        "stream" to "🖼️",
    )
    val msg = buildString {
        appendLine("📖 Built-in commands (handled by the app, no LLM cost):")
        appendLine()
        // Someone else's chat lists only what it may use.
        BUILT_IN_COMMANDS.filter { (c, _) -> forOwner || "/$c" in OPEN_BUILT_INS }.forEach { (c, d) ->
            val icon = icons[c] ?: "•"
            appendLine("$icon /$c — $d")
        }
        appendLine()
        append("Anything else is sent to the model as usual.")
    }
    try { client.sendMessage(chatId, msg) } catch (_: Throwable) {}
}

/**
 * Edit every Telegram approval-keyboard message we registered for [chatId] to a
 * "cancelled" placeholder, so the user doesn't end up with a chat full of dead
 * keyboards after /stop or /new. Tries best-effort; failures are logged not surfaced.
 */
internal suspend fun TelegramBotService.cancelStaleApprovalKeyboards(chatId: Long, reason: String) {
    // Snapshot the entries we want to cancel before clearing, so a concurrent
    // resolve doesn't double-edit a message.
    val entries = ApprovalPromptRegistry.snapshotForChat(chatId)
    for ((toolCallId, entry) in entries) {
        try {
            // Note: editMessageText doesn't carry replyMarkup, so the inline keyboard
            // buttons stay visible. That's OK — tapping them now hits "tool no longer
            // active" / "already resolved" which is correct.
            client.editMessageText(
                chatId = entry.chatId,
                messageId = entry.messageId,
                text = "❌ Cancelled by $reason",
                parseMode = null,
            )
        } catch (e: Throwable) {
            Log.w(TAG, "cancelStaleApprovalKeyboards: edit failed for $toolCallId", e)
        }
    }
    ApprovalPromptRegistry.clearChat(chatId)
}

internal suspend fun TelegramBotService.handleResetCommand(
    chatId: Long,
    forOwner: Boolean,
    heldBefore: Long = Long.MAX_VALUE,
    command: String = "/new",
) {
    // Cancel any in-flight generation for the OLD conversation before unmapping it.
    // Otherwise the stuck turn keeps burning tokens even after /new — the user thinks
    // they got a clean slate while the model is still churning on the previous prompt.
    val existing = chatRepo.getByChatId(chatId)
    // A room bound with /room is the owner's own chat (maybe running in the app right now):
    // /new only unbinds it here and never stops, clears or drops it.
    val boundRoom = existing?.let { uuidOrNull(it.conversationId) }
        ?.let { chatService.getConversationFlow(it).value.roomMode.isRoom } == true
    val oldConvId = existing?.let { uuidOrNull(it.conversationId) }
    // Whether the old conversation is shared (his room, or another chat bound to it too), counted while
    // this chat is still bound to it: counted after the unbind below, a conversation this chat shared
    // with one other chat read as not shared, and this /new stopped the other chat's helpers there.
    val oldShared = oldConvId != null && !boundRoom && stopsOwnTurnOnly(chatId, oldConvId)
    // Messages still waiting (behind the running turn, or held for the rest of an album) belong to
    // the old conversation: they go, and each is told. Follow-ups and pieces sent after the /new stay.
    dropQueuedTurns(chatId, heldBefore, command)
    // The running turn is taken now, before the generation stops: stopping it frees the chat for the
    // follow-up kept for after the /new, which becomes the running turn and must not be cancelled.
    val running = takeTurnBefore(chatId, heldBefore)
    // Unbound before the old turn stops, so the kept follow-up that takes the chat then starts the
    // fresh conversation, not the old one. Under the binding lock: a turn answering a message sent
    // after this /new (a backlog) has either looked up the old conversation already (then it is
    // known here) or finds the chat unbound and starts the fresh one.
    val later = bindingLockFor(chatId).withLock {
        chatRepo.deleteByChatId(chatId)
        if (running == null) turnAfter(chatId, heldBefore) else null
    }
    if (oldConvId != null && !boundRoom) {
        if (later != null && later.conversationId == oldConvId) {
            // The message sent after this /new already runs in the old conversation (a backlog that
            // won the race): it, and what it started, go on there. What came before it still stops:
            // a generation it waits behind, and every helper started before it.
            // With the chat unbound, the next /stop here finds no conversation: it stops what that
            // message left running there all the same (until its turn ends, then its helpers only).
            // Recorded first: a turn that ends meanwhile then finds it and marks it ended.
            if (!oldShared) recordStranded(chatId, oldConvId, later)
            stopAheadOf(chatId, oldConvId, later, ownTurnOnly = oldShared)
            // A clean approval slate, as /new promises: that message asks again for what the old
            // chat had allowed.
            me.rerere.rikkahub.data.ai.tools.ToolApprovalAllowList.clearChat(oldConvId)
        } else {
            runCatching { chatService.stopGeneration(oldConvId) }
            // /new also drops the old conversation's "Allow for this chat" grants so
            // a fresh conversation starts with a clean approval slate. "Always Allow"
            // grants persist (they live in DataStore, scoped globally — the user
            // revokes them via Settings → Tool approvals).
            me.rerere.rikkahub.data.ai.tools.ToolApprovalAllowList.clearChat(oldConvId)
            // Drop the system-prompt addendum too; the next inbound message rebuilds
            // it with the firstTurnOfChat hint set, matching a true fresh chat.
            me.rerere.rikkahub.data.ai.tools.ConversationSystemAddendum.clear(oldConvId)
            // Drop the in-memory ChatService session entry so a straggler can't
            // resurrect the conversation by writing back via getOrCreateSession.
            chatService.dropSession(oldConvId)
            // Release any headless browser session held for this conv — browser_done no
            // longer auto-releases (so sessions persist across LLM turns), so /new is
            // the user's explicit close signal. Releases ~30 MB and unbinds the
            // BrowserController so the next browser_open starts fresh.
            runCatching {
                me.rerere.rikkahub.browser.BrowserController.unbindHeadless(oldConvId.toString())
                me.rerere.rikkahub.browser.HeadlessBrowserSessionPool.release(oldConvId.toString())
            }
        }
    }
    // Cancel the parked handleLlmTurn coroutine if any so the per-chat mutex
    // releases. Without this, the user's next message bounces off tryLock forever.
    running?.cancelAndJoin()
    // Only once the old turn has stopped: a keyboard it posted in the meantime would stay looking live.
    // Edit dead approval keyboards in place so the user knows tapping them won't do anything, then
    // drop the registry entries; drop any unanswered ask_user clarify, so the next message starts
    // fresh instead of being swallowed as the answer to a question from the discarded conversation.
    // Not while the message sent after this /new runs: they are its own.
    if (later == null) {
        cancelStaleApprovalKeyboards(chatId, reason = "/new")
        clearClarifyForChat(chatId)
    }
    // Someone else's chat hears nothing about his model (as /start).
    val msg = if (!forOwner) {
        "🆕 Fresh conversation started. What's up?"
    } else {
        val (modelName, _) = activeModelDisplay(chatId)
        """
            🆕 Fresh conversation started.

            I'm running $modelName. What's up?
        """.trimIndent()
    }
    try { client.sendMessage(chatId, msg) } catch (_: Throwable) {}
}

internal suspend fun TelegramBotService.handleStopCommand(
    chatId: Long,
    heldBefore: Long = Long.MAX_VALUE,
    command: String = "/stop",
) {
    // Messages still waiting (held for the rest of an album, or behind a running turn) are stopped
    // too, as the app's Stop holds its queue; that holds even before the chat has a conversation.
    // Each is told it was not processed; follow-ups and pieces sent after the /stop stay.
    val dropped = dropQueuedTurns(chatId, heldBefore, command)
    // The running turn is taken now, before the generation stops: stopping it frees the chat for the
    // follow-up kept for after the /stop, which becomes the running turn and must not be cancelled.
    val running = takeTurnBefore(chatId, heldBefore)
    val later = if (running == null) turnAfter(chatId, heldBefore) else null
    val mapping = chatRepo.getByChatId(chatId)
    if (later != null) {
        // The turn running answers a message sent after this /stop (a backlog): it, and what it
        // started, go on. What came before it still stops: a generation it waits behind, and every
        // helper started before it, so "Nothing to stop" never leaves one running.
        val convId = later.conversationId ?: uuidOrNull(mapping?.conversationId)
        val stoppedAhead = convId != null && stopAheadOf(chatId, convId, later)
        // And what a /new left running in the conversation it unbound, unless it is that message's own.
        val strandedStopped = stopStranded(chatId, except = convId, later = later)
        val text = if (dropped > 0 || stoppedAhead || strandedStopped) "🛑 Stopped what came before this /stop. The message after it is being answered."
        else "🛑 Nothing to stop: the message after this /stop is being answered."
        try { client.sendMessage(chatId, text) } catch (_: Throwable) {}
        return
    }
    // The conversation to stop: the running turn's own (a /new can unbind it from the chat while the
    // turn runs), else the chat's.
    val convId = running?.let { conversationOf(it) } ?: mapping?.let { bound ->
        uuidOrNull(bound.conversationId) ?: run {
            running?.cancelAndJoin()
            try { client.sendMessage(chatId, "🛑 Could not resolve the conversation id. Try /new.") } catch (_: Throwable) {}
            return
        }
    }
    if (convId == null) {
        // No conversation yet (its first message is still starting, or a /new just unbound it).
        running?.cancelAndJoin()
        // What a /new left running in the conversation it unbound stops too.
        val strandedStopped = stopStranded(chatId, except = null)
        val text = if (dropped == 0 && running == null && !strandedStopped) "🛑 Nothing to stop — no active conversation in this chat."
        else "🛑 Stopped. Send a new message when you're ready."
        try { client.sendMessage(chatId, text) } catch (_: Throwable) {}
        return
    }
    // Someone else's chat on a conversation it shares (his room, or one another chat is bound
    // to too) stops only its own turn here, never his room's reply or his sub-agents.
    val ownTurnOnly = stopsOwnTurnOnly(chatId, convId)
    if (!ownTurnOnly) chatService.stopGeneration(convId)
    // And what a /new left running in the conversation it unbound.
    stopStranded(chatId, except = convId)
    // ALSO cancel the handleLlmTurn coroutine if it's parked waiting for a new
    // generation that won't come (typical when /stop is sent during the gap between
    // approval iterations). Without this, the per-chat mutex stays held forever.
    running?.cancelAndJoin()
    cancelStaleApprovalKeyboards(chatId, reason = "/stop")
    // Drop any unanswered ask_user clarify so the user's next message starts a new turn
    // instead of being consumed as the answer to the stopped turn's question.
    clearClarifyForChat(chatId)
    // Phase 11: cascading /stop. Cancel every active sub-agent dispatched from this
    // parent conversation. Spec hard constraint 8: "every model stops" — single tick.
    val cancelledSubAgents = if (ownTurnOnly) 0 else runCatching {
        org.koin.java.KoinJavaComponent.getKoin()
            .get<me.rerere.rikkahub.subagent.SubAgentRegistry>()
            .cancelAllForParent(convId.toString())
    }.getOrDefault(0)
    val msg = if (cancelledSubAgents > 0) {
        "🛑 Generation cancelled (also stopped $cancelledSubAgents sub-agent${if (cancelledSubAgents == 1) "" else "s"}). Send a new message when you're ready."
    } else {
        "🛑 Generation cancelled. Send a new message when you're ready."
    }
    try { client.sendMessage(chatId, msg) } catch (_: Throwable) {}
}

internal suspend fun TelegramBotService.handleStatusCommand(chatId: Long) {
    val s = settingsStore.settingsFlow.value
    val assistant = assistantForChat(chatId, s)
    val effectiveModelId = assistant.chatModelId ?: s.chatModelId
    val provider = s.providers.firstOrNull { p -> p.models.any { it.id == effectiveModelId } }
    val model = provider?.models?.firstOrNull { it.id == effectiveModelId }
    val modelLabel = model?.displayName?.takeIf { it.isNotBlank() }
        ?: model?.modelId?.takeIf { it.isNotBlank() }
        ?: "(none configured)"
    val providerLabel = provider?.name ?: "(no provider)"
    val tokenLabel = assistant.maxTokens?.let { "$it tokens" } ?: "provider default"
    val cfg = cfgSafe()
    val whitelistCount = cfg?.whitelist?.size ?: 0
    val whitelistLabel = if (whitelistCount == 1) "1 chat" else "$whitelistCount chats"

    val msg = buildString {
        appendLine("📊 Axon Agent status")
        appendLine()
        appendLine("${if (isRunning) "🟢" else "🔴"} Service: ${if (isRunning) "running" else "stopped"}")
        appendLine("👤 Assistant: ${assistant.name.ifBlank { "(default)" }}")
        appendLine("🧠 Model: $modelLabel ($providerLabel)")
        appendLine("⚡ Max output tokens: $tokenLabel")
        append("✅ Whitelist: $whitelistLabel")
    }
    try { client.sendMessage(chatId, msg) } catch (_: Throwable) {}
}

/**
 * (label, providerName) for the assistant's currently active chat model. Falls back to
 * sensible placeholders so callers can string-format without null guards.
 */
internal suspend fun TelegramBotService.activeModelDisplay(chatId: Long): Pair<String, String> {
    val s = settingsStore.settingsFlow.value
    val assistant = assistantForChat(chatId, s)
    val effectiveModelId = assistant.chatModelId ?: s.chatModelId
    val provider = s.providers.firstOrNull { p -> p.models.any { it.id == effectiveModelId } }
    val model = provider?.models?.firstOrNull { it.id == effectiveModelId }
    val modelName = model?.displayName?.takeIf { it.isNotBlank() }
        ?: model?.modelId?.takeIf { it.isNotBlank() }
        ?: "the active model"
    val providerName = provider?.name ?: ""
    return modelName to providerName
}

internal suspend fun TelegramBotService.cfgSafe(): me.rerere.rikkahub.data.telegram.TelegramBotConfig? = try {
    prefs.current()
} catch (_: Throwable) { null }

/**
 * Phase 7.3 - splits an optional leading "confirm" token from a global-mutating
 * command's argument: "/model confirm gpt-x" -> (true, "gpt-x"). Used by /model and
 * /ratelimit, whose mutations apply to EVERY chat with the bot and therefore require a
 * two-step invocation instead of a single message.
 */
internal fun splitTelegramConfirm(arg: String): Pair<Boolean, String> {
    val t = arg.trim()
    if (t.isEmpty()) return false to ""
    if (t.equals("confirm", ignoreCase = true)) return true to ""
    if (t.startsWith("confirm ", ignoreCase = true)) return true to t.substring(8).trim()
    return false to t
}

internal suspend fun TelegramBotService.handleModelCommand(chatId: Long, arg: String) {
    val s = settingsStore.settingsFlow.value
    val assistant = assistantForChat(chatId, s)
    val enabledProviders = s.providers
        .filter { it.enabled }
        .filter { p -> p.models.any { it.type == me.rerere.ai.provider.ModelType.CHAT } }
    val allModels = enabledProviders
        .flatMap { p -> p.models.map { p to it } }
        .filter { (_, m) -> m.type == me.rerere.ai.provider.ModelType.CHAT }

    if (arg.isBlank()) {
        // No arg — interactive picker. Two-step when 2+ providers expose chat models
        // (issue #1: a flat keyboard with all models hits Telegram's per-message
        // inline-keyboard cap when the user has many providers × models, and the bot
        // silently sends nothing). Single-provider stays one-step so a small setup
        // doesn't pay the extra tap.
        if (allModels.isEmpty()) {
            try {
                client.sendMessage(
                    chatId,
                    "🧠 No chat models configured. Add a provider in the app settings first.",
                )
            } catch (_: Throwable) {}
            return
        }

        // Reset both registries — fresh /model invocation invalidates any stale tokens
        // from a prior picker still in scrollback.
        ModelPickRegistry.clear()
        ProviderPickRegistry.clear()

        val effectiveModelId = assistant.chatModelId ?: s.chatModelId
        val currentPair = allModels.firstOrNull { (_, m) -> m.id == effectiveModelId }
        val currentHeader = if (currentPair != null) {
            val name = currentPair.second.displayName.ifBlank { currentPair.second.modelId }
            "🧠 Current model: <b>${TelegramHtmlRenderer.escape(name)}</b> (${TelegramHtmlRenderer.escape(currentPair.first.name)})\n\n"
        } else "🧠 Current model: <i>not set</i>\n\n"

        if (enabledProviders.size >= 2) {
            // Step 1 — provider picker. Counts include all chat models per provider so
            // the user can preview which provider has what without tapping in.
            val text = currentHeader + "Tap a provider to see its models:"
            val keyboard = buildProviderKeyboard(enabledProviders, currentPair?.first?.id)
            try {
                client.sendMessage(
                    chatId = chatId,
                    text = text,
                    parseMode = PARSE_MODE_HTML,
                    replyMarkup = keyboard,
                )
            } catch (_: Throwable) {}
            return
        }

        // Single-provider shortcut — skip the provider step but still register
        // the provider so Prev/Next callbacks resolve. No back-to-providers row
        // since there's nowhere to go back to.
        val onlyProvider = enabledProviders.first()
        val providerModels = allModels.filter { (p, _) -> p.id == onlyProvider.id }
        val providerToken = ProviderPickRegistry.register(onlyProvider.id.toString())
        val text = buildModelPickerText(
            currentHeader = currentHeader,
            providerName = null,  // header doesn't repeat the provider name in single-provider mode
            modelCount = providerModels.size,
            page = 0,
        )
        val keyboard = buildModelKeyboard(
            allModels = providerModels,
            page = 0,
            providerToken = providerToken,
            currentModelId = effectiveModelId,
            showBackButton = false,
        )
        try {
            client.sendMessage(
                chatId = chatId,
                text = text,
                parseMode = PARSE_MODE_HTML,
                replyMarkup = keyboard,
            )
        } catch (_: Throwable) {}
        return
    }

    // Phase 7.3 - /model <name> mutates the GLOBAL assistant model and any whitelisted
    // chat can run it. Require an explicit confirmation step: bare /model still opens the
    // picker, /model confirm <name> applies.
    val (modelConfirmed, modelArg) = splitTelegramConfirm(arg)
    if (!modelConfirmed) {
        try {
            client.sendMessage(
                chatId,
                "⚠️ Switching the model changes it for ${assistant.name.ifBlank { "this chat's assistant" }} in every chat that uses it.\n\n" +
                    "To apply, reply:\n/model confirm ${arg.take(80)}",
            )
        } catch (_: Throwable) {}
        return
    }
    if (modelArg.isBlank()) {
        try { client.sendMessage(chatId, "🧠 Usage: /model confirm <name> (or /model with no argument to browse).") } catch (_: Throwable) {}
        return
    }

    val needle = modelArg.lowercase()
    val match = allModels.firstOrNull { (_, m) ->
        m.displayName.equals(modelArg, ignoreCase = true) || m.modelId.equals(modelArg, ignoreCase = true)
    } ?: allModels.firstOrNull { (_, m) ->
        m.displayName.lowercase().contains(needle) || m.modelId.lowercase().contains(needle)
    }
    if (match == null) {
        try {
            client.sendMessage(chatId, "🧠 No chat model matches \"$modelArg\". Send /model with no argument to see the list.")
        } catch (_: Throwable) {}
        return
    }

    val (provider, model) = match
    // Update the assistant's chatModelId so the next turn uses this model (its crew members that
    // ran on the old one follow).
    settingsStore.update { settings -> settings.withAssistantModel(assistant.id, model.id) }
    try {
        val name = model.displayName.ifBlank { model.modelId }
        client.sendMessage(chatId, "🔄 Switched to $name (${provider.name}).")
    } catch (_: Throwable) {}
}

internal suspend fun TelegramBotService.handleRateLimitCommand(chatId: Long, arg: String) {
    val s = settingsStore.settingsFlow.value
    val assistant = assistantForChat(chatId, s)
    if (arg.isBlank()) {
        val current = assistant.maxTokens?.let { "$it tokens" } ?: "provider default (unlimited within model context)"
        val msg = """
            ⚡ Max output tokens: $current

            To set a cap: /ratelimit <number>
            To remove: /ratelimit clear
        """.trimIndent()
        try { client.sendMessage(chatId, msg) } catch (_: Throwable) {}
        return
    }
    // Phase 7.3 - same confirmation rule as /model: the cap applies to this chat's
    // assistant in every chat that uses it.
    val (limitConfirmed, limitArg) = splitTelegramConfirm(arg)
    if (!limitConfirmed) {
        try {
            client.sendMessage(
                chatId,
                "⚠️ This sets the max-output-token cap for ${assistant.name.ifBlank { "this chat's assistant" }} in every chat that uses it.\n\n" +
                    "To apply, reply:\n/ratelimit confirm ${arg.take(40)}",
            )
        } catch (_: Throwable) {}
        return
    }
    if (limitArg.isBlank()) {
        try { client.sendMessage(chatId, "⚡ Usage: /ratelimit confirm <1..200000 | clear>.") } catch (_: Throwable) {}
        return
    }
    // Resolve the arg to either:
    //   null  → "clear" (remove cap)  — covers "clear"/"none"/"off"/"0"
    //   Int   → the requested cap value
    //   -1    → parse error (unrecognised string)
    //   -2    → out of range numeric
    val isClearKeyword = limitArg.equals("clear", ignoreCase = true) ||
        limitArg.equals("none", ignoreCase = true) ||
        limitArg.equals("off", ignoreCase = true) ||
        limitArg == "0"
    val parsedInt = if (isClearKeyword) null else limitArg.toIntOrNull()
    val newCap: Int?
    val parseError: String?
    when {
        isClearKeyword -> { newCap = null; parseError = null }
        parsedInt != null && parsedInt in 1..200_000 -> { newCap = parsedInt; parseError = null }
        parsedInt != null -> {
            // Numeric but out of range.
            newCap = null
            parseError = "⚡ Value out of range. Use 1..200000, or 'clear' to remove the cap."
        }
        else -> {
            // Not a number, not a keyword. Truncate arg in case it's very long.
            newCap = null
            parseError = "⚡ Could not parse \"${limitArg.take(40)}\". Use a number or 'clear'."
        }
    }
    if (parseError != null) {
        try { client.sendMessage(chatId, parseError) } catch (_: Throwable) {}
        return
    }
    settingsStore.update { settings ->
        settings.copy(
            assistants = settings.assistants.map {
                if (it.id == assistant.id) it.copy(maxTokens = newCap) else it
            }
        )
    }
    val msg = if (newCap == null) "⚡ Max-token cap removed."
    else "⚡ Max output tokens set to $newCap."
    try { client.sendMessage(chatId, msg) } catch (_: Throwable) {}
}

/**
 * True if this chat's conversation has any Tool part that's been approved (or auto-
 * approved) but hasn't finished executing yet — typically a tool that backgrounded the
 * app to another activity (take_photo to camera, launch_app, system intents). The
 * tryLock-fail path treats this the same as a parked approval keyboard: a fresh user
 * message means abandon the in-flight tool, not bounce.
 */
internal suspend fun TelegramBotService.hasInFlightApprovedTool(chatId: Long): Boolean {
    val mapping = runCatching { chatRepo.getByChatId(chatId) }.getOrNull() ?: return false
    val convId = runCatching { Uuid.parse(mapping.conversationId) }.getOrNull() ?: return false
    val conv = runCatching { chatService.getConversationFlow(convId).value }.getOrNull() ?: return false
    return inFlightApprovedTool(conv.currentMessages)
}

/**
 * A tool that was let through and is still running (not waiting, no output yet). A running
 * record_audio does not count: a new message while it records is bounced ("still generating"), not
 * taken as "drop the stuck turn", which cancelled the recording and lost its file. Nor does a question
 * he just answered (ask_user runs nothing): a second message sent right after the answer would
 * otherwise cancel the turn that is about to go on with it.
 */
internal fun inFlightApprovedTool(messages: List<me.rerere.ai.ui.UIMessage>): Boolean = messages
    .flatMap { it.parts.filterIsInstance<UIMessagePart.Tool>() }
    .any { !it.isPending && !it.isExecuted && it.toolName != "record_audio" && it.toolName != "ask_user" }

/**
 * Whether a stop from [chatId] may only cancel that chat's own turn: it is not his own chat and
 * its conversation is shared (a room, or another chat is bound to it too), so stopping the
 * conversation would stop his room's reply and his sub-agents.
 */
internal suspend fun TelegramBotService.stopsOwnTurnOnly(chatId: Long, convId: Uuid): Boolean {
    if (!notOwnerChat(chatId, me.rerere.rikkahub.data.ai.tools.TelegramOwnerChat.orNull())) return false
    val isRoom = conversationRepo.getConversationById(convId)?.roomMode?.isRoom
        ?: chatService.getConversationFlow(convId).value.roomMode.isRoom
    return isRoom || chatRepo.chatIdsFor(convId.toString()).size > 1
}

/**
 * Quietly cancel the prior turn for [chatId] without sending a "🛑 Cancelled" message.
 * Used by the auto-/stop path when the user sends a new text message while a Pending
 * tool approval is parked — they're implicitly asking us to drop the stuck turn and
 * answer the new question instead, so we cancel without noise.
 */
internal suspend fun TelegramBotService.autoCancelStuckTurn(chatId: Long) {
    val mapping = chatRepo.getByChatId(chatId) ?: return
    val convId = runCatching { Uuid.parse(mapping.conversationId) }.getOrNull() ?: return
    // As /stop: someone else's chat on a shared conversation cancels only its own turn.
    val ownTurnOnly = stopsOwnTurnOnly(chatId, convId)
    if (!ownTurnOnly) chatService.stopGeneration(convId)
    turnJobs.remove(chatId)?.let { runCatching { it.cancelAndJoin() } }
    cancelStaleApprovalKeyboards(chatId, reason = "auto-cancelled by new message")
    if (!ownTurnOnly) runCatching {
        org.koin.java.KoinJavaComponent.getKoin()
            .get<me.rerere.rikkahub.subagent.SubAgentRegistry>()
            .cancelAllForParent(convId.toString())
    }
}

/**
 * Rescue an image artifact when the model called an image-producing tool but forgot
 * to chain into `telegram_send_photo`. Returns true if we actually dispatched a
 * photo to Telegram, false if there was nothing to rescue.
 *
 * Covered tools (and the JSON-output key they each use for the file path):
 *  - `take_screenshot` — writes `gallery_path` (Pictures/RikkaHub/Screenshots) +
 *    `file_path` (cache).
 *  - `take_photo` — writes `gallery_path` (cache).
 *  - `browser_screenshot` — writes `file_path` (cache/browser-shots).
 *  - `show_image` — writes `path`.
 *
 * Walks the most recent assistant message's tool calls newest-first, finds the
 * first one matching the allowlist whose output JSON has `success: true` and any of
 * the recognised path keys pointing at an existing local image file, then sends
 * that file via the Telegram Bot API with a caption that explains the rescue.
 */
internal suspend fun TelegramBotService.tryRescueImageFromTurn(
    convId: Uuid,
    baselineMessageCount: Int,
    chatId: Long,
): Boolean {
    val lastAssistant = runCatching {
        val conv = chatService.getConversationFlow(convId).value
        conv.currentMessages.drop(baselineMessageCount)
            .lastOrNull { it.role == MessageRole.ASSISTANT }
    }.getOrNull() ?: return false
    val tools = lastAssistant.parts.filterIsInstance<UIMessagePart.Tool>()
    if (tools.isEmpty()) return false
    // Tools that produce a single image file we can re-upload as a photo. Order
    // doesn't matter — we walk the assistant's tool calls newest-first.
    val rescueable = setOf(
        "take_screenshot",
        "take_photo",
        "browser_screenshot",
        "show_image",
    )
    // Walk newest-first so if the model took multiple screenshots we send the last one.
    for (tool in tools.reversed()) {
        if (tool.toolName !in rescueable) continue
        val outText = tool.output.filterIsInstance<UIMessagePart.Text>()
            .filterNot { it.metadata?.containsKey(me.rerere.rikkahub.data.ai.BUDGET_NOTE_KEY) == true }
            .joinToString("") { it.text }
        val parsed = runCatching {
            kotlinx.serialization.json.Json.parseToJsonElement(outText)
                as? kotlinx.serialization.json.JsonObject
        }.getOrNull() ?: continue
        // Tools emit success either as a JSON boolean (`put("success", true)`) or
        // a quoted-string boolean. JsonPrimitive.booleanOrNull handles the boolean
        // case; toBooleanStrictOrNull catches the string case. Either path = ok.
        val ok = parsed["success"]?.jsonPrimitive?.let { p ->
            p.booleanOrNull ?: p.contentOrNull?.toBooleanStrictOrNull()
        } == true
        if (!ok) continue
        val path = parsed["gallery_path"]?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.isNotBlank() && !it.startsWith("(") }
            ?: parsed["file_path"]?.jsonPrimitive?.contentOrNull
            ?: parsed["path"]?.jsonPrimitive?.contentOrNull
            ?: continue
        val file = java.io.File(path)
        if (!file.exists() || !file.isFile) continue
        val caption = when (tool.toolName) {
            "take_screenshot" ->
                "📸 (rescued — model took the screenshot but didn't reply with a description)"
            "take_photo" ->
                "📸 (rescued — model captured the photo but didn't reply with a description)"
            "browser_screenshot" ->
                "📸 (rescued — model captured the browser page but didn't reply with a description)"
            "show_image" ->
                "📸 (rescued — model surfaced an image but didn't reply with a description)"
            else ->
                "📸 (rescued — model captured an image but didn't reply with a description)"
        }
        return runCatching {
            client.sendPhoto(chatId, file, caption)
            Log.i(TAG, "tryRescueImageFromTurn: sent ${tool.toolName} artifact to chat=$chatId path=$path")
            true
        }.getOrElse {
            Log.w(TAG, "tryRescueImageFromTurn: sendPhoto failed", it)
            false
        }
    }
    return false
}

/** How long /doctor waits for a check still running when its report went out (then it says to ask again). */
internal const val DOCTOR_SCAN_WAIT_MS = 3 * 60_000L

/**
 * /doctor — run all DoctorChecks and stream the formatted report back to Telegram.
 * Same data the in-app Doctor screen renders; useful when the user is remote and only
 * has Telegram. Runs the checks inline (so cron/foreground tools see the same Conext).
 */
internal suspend fun TelegramBotService.handleDoctorCommand(chatId: Long) {
    try { client.sendChatAction(chatId, "typing") } catch (_: Throwable) {}
    val startedAtMs = System.currentTimeMillis()
    val results = runCatching { doctorChecks.runAll() }.getOrElse {
        try {
            client.sendMessage(
                chatId,
                "🩺 Doctor failed to run: ${it::class.simpleName}: ${it.message ?: "(no message)"}",
            )
        } catch (_: Throwable) {}
        return
    }
    val report = me.rerere.rikkahub.ui.pages.setting.doctor.DoctorReport.format(applicationContext, results)
    // Chunk on raw text and send each chunk wrapped in <pre>...</pre> for monospace
    // rendering. Skip sendChunked's markdown→HTML pass (it would mangle the report's
    // existing layout); use the HTML parse mode directly with our own escaping.
    val chunks = chunk(report, MAX_CHARS - 16)  // leave room for the <pre> wrapper
    for (c in chunks) {
        val html = "<pre>${TelegramHtmlRenderer.escape(c)}</pre>"
        runCatching {
            client.sendMessage(chatId, html, parseMode = PARSE_MODE_HTML)
        }.onFailure {
            // Fallback to plain text if HTML send fails for any reason.
            runCatching { client.sendMessage(chatId, c) }
        }
    }
    // Surface AutoFix actions as inline-keyboard buttons. Without this, the /doctor
    // Telegram surface tells the user what's broken but not that an in-app one-tap
    // remedy exists — they had to know to open Settings → Doctor to find the button.
    // The handler re-runs the checks at tap time, looks up by check.id, and executes
    // FixAction.AutoFix in-process.
    // Bot API caps callback_data at 64 BYTES. Drop any AutoFix whose `dfix:<id>` payload
    // would overflow — better to surface no button than ship a keyboard Telegram silently
    // rejects. Author-controlled (DoctorChecks ids) so this is future-proofing; today's
    // ids leave ~33 bytes of headroom.
    val fixable = results.filter { c ->
        val matchesSeverity = c.severity == me.rerere.rikkahub.ui.pages.setting.doctor.Severity.FAIL ||
            c.severity == me.rerere.rikkahub.ui.pages.setting.doctor.Severity.WARN
        val hasAutoFix = c.fix is me.rerere.rikkahub.ui.pages.setting.doctor.FixAction.AutoFix
        if (!matchesSeverity || !hasAutoFix) return@filter false
        val payloadBytes = (DOCTOR_FIX_CB_PREFIX + c.id).toByteArray(Charsets.UTF_8).size
        if (payloadBytes > 64) {
            android.util.Log.w(
                TAG,
                "handleDoctorCommand: skipping AutoFix button for check.id=${c.id} " +
                    "($payloadBytes bytes > 64 cap)",
            )
            false
        } else true
    }
    if (fixable.isNotEmpty()) {
        val markup = buildJsonObject {
            put("inline_keyboard", buildJsonArray {
                fixable.forEach { c ->
                    val af = c.fix as me.rerere.rikkahub.ui.pages.setting.doctor.FixAction.AutoFix
                    add(buildJsonArray {
                        addJsonObject {
                            put("text", "🔧 ${af.label}")
                            put("callback_data", "${DOCTOR_FIX_CB_PREFIX}${c.id}")
                        }
                    })
                }
            })
        }
        val body = "🩺 ${fixable.size} issue${if (fixable.size == 1) "" else "s"} with an in-app fix — tap to run:"
        runCatching {
            client.sendMessage(chatId, body, replyMarkup = markup)
        }
    }
    // A check still running at its deadline (a large database's integrity scan) says its answer shows
    // when the check ends: it comes here as a message of its own once it lands, also when it landed
    // while the report went out (doctorFollowUps).
    val followUps = doctorFollowUps(results, DOCTOR_SCAN_WAIT_MS) {
        runCatching { doctorChecks.runAll(reuseSinceMs = startedAtMs) }
            .onFailure { Log.w(TAG, "handleDoctorCommand: the run again failed", it) }
            .getOrNull()
    }
    for (line in followUps) {
        runCatching { client.sendMessage(chatId, line) }
            .onFailure { Log.w(TAG, "handleDoctorCommand: a follow-up was not sent", it) }
    }
}

/**
 * What /doctor sends after its report for the rows whose check was still running then
 * ([me.rerere.rikkahub.ui.pages.setting.doctor.DoctorCheck.awaits]). Once one lands within [waitMs]:
 * each such row's answer, from the checks run again by [runAgain] (the answer reused, no second
 * scan); nothing when that run fails. Past [waitMs] (a scan that never ends must not hold the command
 * for the life of the service): one line per row saying its answer will not come here and to send
 * /doctor again, since those rows said it would. Nothing when no row waits.
 */
internal suspend fun doctorFollowUps(
    results: List<me.rerere.rikkahub.ui.pages.setting.doctor.DoctorCheck>,
    waitMs: Long,
    runAgain: suspend () -> List<me.rerere.rikkahub.ui.pages.setting.doctor.DoctorCheck>?,
): List<String> {
    val waited = results.filter { it.awaits != null }
    if (waited.isEmpty()) return emptyList()
    kotlinx.coroutines.withTimeoutOrNull(waitMs) { me.rerere.rikkahub.ui.pages.setting.doctor.awaitRowAnswers(results) }
        ?: return waited.map { "🩺 ${it.label}: still checking, so its answer will not come here. Send /doctor again later for it." }
    val ids = waited.mapTo(HashSet()) { it.id }
    return runAgain().orEmpty().filter { it.id in ids }.map { "🩺 ${it.label}: ${it.detail}" }
}

/**
 * Handle a `dfix:<check_id>` callback — the CONFIRMATION step (Phase 7.7). A bare tap
 * used to execute an in-process repair immediately; it now only edits the message to a
 * confirm prompt. [handleDoctorFixConfirmCallback] runs the fix; [handleDoctorFixCancelCallback]
 * dismisses the prompt.
 */
internal suspend fun TelegramBotService.handleDoctorFixCallback(cq: TelegramCallbackQuery) {
    val checkId = cq.data.removePrefix(DOCTOR_FIX_CB_PREFIX).trim()
    if (checkId.isEmpty()) {
        client.answerCallbackQuery(cq.callbackQueryId, "malformed fix callback")
        return
    }
    client.answerCallbackQuery(cq.callbackQueryId, "Confirm?")
    val msgId = cq.messageId
    val prompt = "🔧 Run this fix?\n\n<code>$checkId</code>\n\nThis executes an in-app repair. Tap Confirm to proceed."
    val markup = buildJsonObject {
        put("inline_keyboard", buildJsonArray {
            add(buildJsonArray {
                addJsonObject {
                    put("text", "✅ Confirm")
                    put("callback_data", "${DOCTOR_FIX_CONFIRM_CB_PREFIX}$checkId")
                }
                addJsonObject {
                    put("text", "✖ Cancel")
                    put("callback_data", "${DOCTOR_FIX_CANCEL_CB_PREFIX}$checkId")
                }
            })
        })
    }
    runCatching {
        client.editMessageText(
            cq.chatId,
            msgId,
            prompt,
            parseMode = PARSE_MODE_HTML,
            replyMarkup = markup,
        )
    }
}

/** Phase 7.7 - dismiss an AutoFix confirmation prompt without running anything. */
internal suspend fun TelegramBotService.handleDoctorFixCancelCallback(cq: TelegramCallbackQuery) {
    client.answerCallbackQuery(cq.callbackQueryId, "Cancelled")
    runCatching { client.editMessageText(cq.chatId, cq.messageId, "✖ Fix cancelled.") }
}

/**
 * Phase 7.7 - the CONFIRMED half of the /doctor AutoFix flow. Re-runs the full
 * DoctorChecks suite at tap-time (rather than caching the FixAction.run lambda from the
 * /doctor invocation, which would leak across restarts and grow unbounded), locates the
 * matching check by id, and executes its FixAction.AutoFix.
 *
 * The button message is edited in place: "Running…" → result. If the underlying check
 * no longer surfaces an AutoFix (the corruption auto-cleared, the user already fixed
 * it from the app, etc.), the message is replaced with a "no longer applicable" note.
 */
internal suspend fun TelegramBotService.handleDoctorFixConfirmCallback(cq: TelegramCallbackQuery) {
    val checkId = cq.data.removePrefix(DOCTOR_FIX_CONFIRM_CB_PREFIX).trim()
    if (checkId.isEmpty()) {
        client.answerCallbackQuery(cq.callbackQueryId, "malformed fix callback")
        return
    }
    // Ack fast so Telegram's button spinner clears. The actual fix may take seconds.
    client.answerCallbackQuery(cq.callbackQueryId, "Running…")
    val msgId = cq.messageId
    runCatching { client.editMessageText(cq.chatId, msgId, "🔧 Running fix for $checkId…") }
    val results = runCatching { doctorChecks.runAll() }.getOrElse {
        val msg = "🩺 Doctor re-run failed: ${it::class.simpleName}: ${it.message ?: "(no message)"}"
        runCatching { client.editMessageText(cq.chatId, msgId, msg) }
        return
    }
    val match = results.firstOrNull { it.id == checkId }
    val af = match?.fix as? me.rerere.rikkahub.ui.pages.setting.doctor.FixAction.AutoFix
    if (af == null) {
        val msg = "✅ ${match?.label ?: checkId}: no longer needs a fix."
        runCatching { client.editMessageText(cq.chatId, msgId, msg) }
        return
    }
    val outcome = runCatching { af.run() }
    val body = outcome.fold(
        onSuccess = { r ->
            val icon = if (r.ok) "✅" else "❌"
            "$icon ${match.label}: ${r.message}"
        },
        onFailure = { t ->
            "❌ ${match.label}: ${t::class.simpleName}: ${t.message ?: "(no message)"}"
        },
    )
    runCatching { client.editMessageText(cq.chatId, msgId, body) }
}

/**
 * `/stream` — show or toggle whether tool screenshots auto-stream to this chat.
 * No arg = show + toggle. Arg `on` / `off` = set explicitly. Stored globally on the
 * bot config (not per-chat) since users with one Telegram account → one bot expect
 * one knob; both streamers read the same flag.
 */
internal suspend fun TelegramBotService.handleStreamCommand(chatId: Long, arg: String) {
    val current = runCatching { prefs.current().streamScreenshots }.getOrDefault(false)
    val target: Boolean? = when (arg.trim().lowercase()) {
        "" -> !current  // toggle
        "on", "true", "yes", "1", "enable", "enabled" -> true
        "off", "false", "no", "0", "disable", "disabled" -> false
        else -> null
    }
    if (target == null) {
        try {
            client.sendMessage(
                chatId,
                "🖼️ Auto-stream is currently ${if (current) "ON" else "OFF"}. " +
                    "Use /stream on or /stream off to set explicitly, or /stream alone to toggle.",
            )
        } catch (_: Throwable) {}
        return
    }
    runCatching { prefs.update { it.copy(streamScreenshots = target) } }
    val msg = if (target) {
        "🖼️ Auto-stream ON. Screenshots will be sent here after each browser action and after every interactive tool fires."
    } else {
        "🖼️ Auto-stream OFF. Tool screenshots will NOT be sent. Re-enable with /stream on."
    }
    try { client.sendMessage(chatId, msg) } catch (_: Throwable) {}
}

/**
 * Push the canonical built-in command list to Telegram + any custom commands the LLM
 * has previously persisted via telegram_set_commands. Called once on bot service
 * start. Without merging the custom commands here, every app restart would silently
 * wipe everything the model has added — the user would lose /weather, /reminder,
 * etc. on every reboot.
 */
internal suspend fun TelegramBotService.registerBuiltInCommandsWithTelegram() {
    try {
        val custom = try { prefs.current().customCommands } catch (_: Throwable) { emptyList() }
        val merged = BUILT_IN_COMMANDS + custom
        val ok = client.setMyCommands(merged)
        Log.i(
            TAG,
            "registerBuiltInCommandsWithTelegram: setMyCommands ok=$ok " +
                "(builtins=${BUILT_IN_COMMANDS.size}, custom=${custom.size})"
        )
    } catch (e: Throwable) {
        Log.w(TAG, "registerBuiltInCommandsWithTelegram failed", e)
    }
}

/**
 * Binds [chatId] to [room]. When the turn of the chat he leaves waits for him (a question, an
 * approval), that turn ends first, the way /new ends it: it holds the chat, and its open question
 * would take the first message he means for the crew as its answer. A crew he leaves is only unbound:
 * what waits there stays, to be answered in the app. A turn that is still working goes on (its reply
 * comes here; a question of its own waits in the app: [TelegramBotService.startClarify]). Returns
 * what he should know about it, or null.
 */
private suspend fun TelegramBotService.bindToRoom(chatId: Long, room: Uuid, heldBefore: Long, command: String): String? {
    val old = uuidOrNull(chatRepo.getByChatId(chatId)?.conversationId)?.takeIf { it != room }
    val oldChat = old?.let { id ->
        chatService.peekConversationState(id)?.takeIf { it.messageNodes.isNotEmpty() } ?: conversationRepo.getConversationById(id)
    }
    val waitsForHim = oldChat?.currentMessages.orEmpty()
        .any { message -> message.parts.any { it is UIMessagePart.Tool && it.isPending } }
    // What he sent before the /room belongs to the chat he leaves; each message is told.
    if (waitsForHim) dropQueuedTurns(chatId, heldBefore, command)
    val running = if (waitsForHim) takeTurnBefore(chatId, heldBefore) else null
    // Bound before the old turn ends, so a message sent after the /room finds the crew ([handleResetCommand]).
    val later = bindingLockFor(chatId).withLock {
        val now = System.currentTimeMillis()
        chatRepo.upsert(me.rerere.rikkahub.data.db.entity.TelegramChatEntity(chatId, room.toString(), now, now))
        if (running == null) turnAfter(chatId, heldBefore) else null
    }
    // A message sent after the /room already runs (a backlog): what waits now is its own.
    if (!waitsForHim || old == null || later != null) return null
    val crew = oldChat?.roomMode?.isRoom == true
    if (!crew) {
        runCatching { chatService.stopGeneration(old) }
            .onFailure { Log.w(TAG, "/room: ending the turn of the chat he left failed", it) }
    }
    running?.cancelAndJoin()
    cancelStaleApprovalKeyboards(chatId, reason = command)
    clearClarifyForChat(chatId)
    return if (crew) "What waited for your answer in the other crew still waits, in the app."
    else "What waited for your answer in the chat you left is cancelled."
}

/**
 * `/room` lists the app's rooms; `/room 2` (or part of its name) makes this Telegram chat talk
 * to that room: every agent answers here under its own name, and @Name asks one. /new goes
 * back to a normal chat.
 */
internal suspend fun TelegramBotService.handleRoomCommand(
    chatId: Long,
    arg: String,
    heldBefore: Long = Long.MAX_VALUE,
    command: String = "/room",
    /** Called before the reply when the chat stays where it was. */
    nothingEnded: () -> Unit = {},
) {
    val rooms = conversationRepo.observeRooms().first()
    val names = settingsStore.settingsFlow.value.assistants.associate { it.id to it.name }
    fun label(room: me.rerere.rikkahub.data.model.Conversation): String {
        val host = room.roomHostId ?: room.assistantId
        val members = me.rerere.rikkahub.room.RoomScheduler.members(host, room.participants).mapNotNull { names[it] }
        return room.title.ifBlank { members.joinToString(", ") }
    }
    val reply = when {
        rooms.isEmpty() -> {
            nothingEnded()
            "No rooms yet. Make one in the app: drawer → Rooms → New room."
        }
        arg.isBlank() -> buildString {
            append("Rooms:\n")
            rooms.forEachIndexed { index, room -> append(index + 1).append(". ").append(label(room)).append('\n') }
            append("\nSend /room <number> to talk to that room here. /new goes back to a normal chat.")
        }
        else -> {
            val pick = arg.toIntOrNull()?.let { rooms.getOrNull(it - 1) }
                ?: rooms.firstOrNull { label(it).contains(arg, ignoreCase = true) }
            if (pick == null || pick.id == uuidOrNull(chatRepo.getByChatId(chatId)?.conversationId)) nothingEnded()
            if (pick == null) {
                "No room matches \"$arg\". Send /room to see them."
            } else {
                val left = bindToRoom(chatId, pick.id, heldBefore, command)
                "Now in ${label(pick)}. Everyone answers here; start with @Name to ask one agent." +
                    left?.let { "\n\n$it" }.orEmpty()
            }
        }
    }
    try { client.sendMessage(chatId, reply) } catch (_: Throwable) {}
}
