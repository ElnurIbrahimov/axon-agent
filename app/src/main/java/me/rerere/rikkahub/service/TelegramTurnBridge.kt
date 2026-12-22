package me.rerere.rikkahub.service

import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.telegram.TelegramHtmlRenderer
import me.rerere.rikkahub.service.TelegramBotService.Companion.MAX_CHARS
import me.rerere.rikkahub.service.TelegramBotService.Companion.PARSE_MODE_HTML
import me.rerere.rikkahub.service.TelegramBotService.Companion.STREAM_EDIT_BURST_THRESHOLD_CHARS
import me.rerere.rikkahub.service.TelegramBotService.Companion.STREAM_EDIT_INTERVAL_MS
import me.rerere.rikkahub.service.TelegramBotService.Companion.STREAM_EDIT_MIN_GAP_MS
import me.rerere.rikkahub.service.TelegramBotService.Companion.STREAM_TICK
import me.rerere.rikkahub.service.TelegramBotService.Companion.TURN_START_WAIT_MS
import me.rerere.rikkahub.service.chat.REPEATED_FAILURE_DENIAL

private const val TAG = "TelegramBotService"

/** How often a room's turn checks for replies that are done. */
private const val ROOM_POLL_MS = 250L

/**
 * The Telegram chat one turn talks to: the owner's chat, replying under the owner's message.
 * [TelegramBotService] implements it over the Bot API; a test stands in a recording fake.
 */
internal interface TelegramTurnOutput {
    suspend fun typing()
    suspend fun sendMessage(text: String, parseMode: String? = null)
    /** True when Telegram took the edit. */
    suspend fun editMessageText(messageId: Long, text: String, parseMode: String? = null): Boolean
    suspend fun deleteMessage(messageId: Long)
    /**
     * The final answer as one or more messages (a document when very long), under the owner's
     * message unless [replyToOwner] is false. Returns the Telegram id of the message it starts in.
     */
    suspend fun sendChunked(text: String, replyToOwner: Boolean = true): Long?
    /** Sets the bot's reaction on one of its messages; false when Telegram refused it. */
    suspend fun setReaction(messageId: Long, emoji: String): Boolean
    /** The final answer into the placeholder: HTML, falling back to plain text. */
    suspend fun editPlaceholderHtml(messageId: Long, text: String)
    suspend fun sendApprovalPrompt(tool: UIMessagePart.Tool)
    suspend fun startClarify(conversationId: Uuid, tool: UIMessagePart.Tool)
    /** Sends an image a tool made this turn when the model forgot to; true if one was sent. */
    suspend fun rescueImageFromTurn(conversationId: Uuid, baselineMessageCount: Int): Boolean
}

/**
 * One Telegram turn after its message is queued (Phase S.6): the reply streams into the
 * placeholder, approvals and ask_user questions go out as keyboards, and the final answer is
 * posted. Moved out of [TelegramBotService.handleLlmTurn] as it was; Telegram is reached only
 * through [out], so the chat-engine rig can drive a real turn. The service keeps the ledger,
 * the headless marks and the conversation reference around it.
 */
internal class TelegramTurnBridge(
    private val chatService: ChatService,
    private val settingsStore: SettingsStore,
    private val scope: CoroutineScope,
    private val out: TelegramTurnOutput,
) {
    /**
     * A room's replies already in Telegram this turn: the reply's id to the Telegram message it
     * starts in (null when Telegram gave none). Only the room job and then [finish] touch it, one
     * after the other (the job is joined first).
     */
    private val roomPosted = LinkedHashMap<Uuid, Long?>()

    /** The placeholder carries a room reply now, or is gone: no more live edits into it. */
    @Volatile
    private var placeholderUsed = false

    /**
     * Waits for the turn behind [ticket], live-editing [placeholderId], and loops while the turn
     * parks on approvals. Returns when the turn has finished with nothing left to approve.
     */
    suspend fun awaitTurn(convId: Uuid, ticket: TurnTicket, placeholderId: Long?, turnBaseline: () -> Int) {
        // Tools we've already prompted for in this turn — tracked so a single tool call
        // doesn't get a second approval bubble if the loop re-enters before the user
        // resolves it.
        val promptedToolCallIds = mutableSetOf<String>()
        var iteration = 0
        // Loop: wait for the current generation to finish, look for any tool calls in
        // Pending state (LLM wants approval to run them), send approval prompts with
        // inline keyboards, and loop back when the user's tap restarts generation.
        // Exits when generation completes with no Pending tools left.
        while (true) {
            // First iteration: 10s cold-start window covers the race between
            // chatService.sendMessage and the job actually starting.
            // Subsequent iterations: we've sent approval prompts and are waiting on
            // the user — there's NO timeout. The user might be away from the phone
            // for hours; the prompt stays valid until they tap (or until app restart
            // since the session is process-local). /stop still cancels via the
            // built-in fast-path that bypasses the per-chat mutex.
            val firstActive = if (iteration == 0) {
                // The message may wait in the queue behind another run first.
                kotlinx.coroutines.withTimeoutOrNull(TURN_START_WAIT_MS) { ticket.started.await() }
            } else {
                chatService.getGenerationJobStateFlow(convId).first { it != null }
            }
            if (firstActive == null) break  // cold-start safety net only

            // Generation is now active — start the streaming jobs for THIS cycle and
            // tear them down the moment it pauses. Without this, the typing indicator
            // and edit attempts would keep firing every few seconds during the
            // user's possibly-long approval wait, wasting battery and Telegram quota.
            val typingJob = scope.launch {
                while (kotlinx.coroutines.currentCoroutineContext()[Job]?.isActive == true) {
                    try { out.typing() } catch (_: Throwable) {}
                    delay(4_000)
                }
            }
            val room = chatService.getConversationFlow(convId).value.roomMode.isRoom
            val editJob = if (room) scope.launch {
                // Only once its own message is in the chat: before that the window may still hold
                // the run queued ahead of it, whose replies are not this turn's.
                relayRoom(convId, placeholderId, ready = { ticket.userMessageId != null }, turnBaseline)
            } else if (placeholderId != null) scope.launch {
                var lastSent = ""
                var lastEditAtMs = 0L
                while (kotlinx.coroutines.currentCoroutineContext()[Job]?.isActive == true) {
                    // Sleep in short steps so a fast burst of new content (long token
                    // chunk landing all at once) can wake the loop early via the
                    // burst threshold, instead of being stuck behind the full cadence.
                    // Was 80 ms: the slice re-renders the transcript
                    // to probe for growth, so 250 ms cuts that work ~3x while the burst
                    // threshold still wakes long-chunk bursts promptly.
                    val pollSliceMs = 250L
                    var sliceWaitedMs = 0L
                    while (sliceWaitedMs < STREAM_EDIT_INTERVAL_MS) {
                        delay(pollSliceMs)
                        sliceWaitedMs += pollSliceMs
                        val peek = renderAssistantStream(convId, finalizing = false, turnBaseline())
                        val grew = peek.length - lastSent.length
                        if (grew >= STREAM_EDIT_BURST_THRESHOLD_CHARS) {
                            val sinceLast = System.currentTimeMillis() - lastEditAtMs
                            if (sinceLast >= STREAM_EDIT_MIN_GAP_MS) break
                        }
                    }
                    val rendered = renderAssistantStream(convId, finalizing = false, turnBaseline())
                    if (rendered.isBlank() || rendered == lastSent) continue
                    if (liveEdit(placeholderId, rendered)) {
                        lastSent = rendered
                        lastEditAtMs = System.currentTimeMillis()
                    }
                }
            } else null

            try {
                // Wait for THIS job to complete (model produced reply OR paused for approval).
                if (iteration == 0) ticket.finished.await() else chatService.getGenerationJobStateFlow(convId).first { it == null }
            } finally {
                // cancelAndJoin (vs plain cancel) waits for any in-flight HTTP edit
                // to actually finish, so a stale streaming edit can't land after the
                // final reply and clobber the placeholder back to "running…".
                try { typingJob.cancelAndJoin() } catch (_: Throwable) {}
                try { editJob?.cancelAndJoin() } catch (_: Throwable) {}
            }

            // Enumerate any tool calls now sitting in Pending. Anything we haven't
            // already sent a keyboard for gets a fresh approval prompt.
            val pendingTools = turnMessagesOf(chatService.getConversationFlow(convId).value.currentMessages, turnBaseline())
                .flatMap { it.parts.filterIsInstance<UIMessagePart.Tool>() }
                .filter { it.isPending }
            if (pendingTools.isEmpty()) break  // no approvals needed → done

            for (tool in pendingTools) {
                if (tool.toolCallId in promptedToolCallIds) continue
                promptedToolCallIds += tool.toolCallId
                // ask_user is interactive, not a permission gate: render its questions as a
                // clarify keyboard instead of an approve/deny card, and skip the failure
                // circuit breaker (it collects an answer, it doesn't "fail").
                if (tool.toolName == "ask_user") {
                    scope.launch { out.startClarify(convId, tool) }
                    continue
                }
                // Retry circuit breaker: if the same tool has already returned an
                // error envelope >=3 times in this turn, auto-deny the next call
                // instead of asking the user to approve another doomed retry. The
                // model gets back a synthetic envelope and is forced to give up +
                // report. Stops approval-flood when a smaller model ignores the
                // "one failed call is information, not a retry" rule from SOUL.
                val recentFailures = recentFailedRunsOf(convId, tool.toolName, turnBaseline())
                if (recentFailures >= 3) {
                    scope.launch {
                        chatService.handleToolApproval(
                            conversationId = convId,
                            toolCallId = tool.toolCallId,
                            approved = false,
                            reason = "$REPEATED_FAILURE_DENIAL: ${tool.toolName} returned an error $recentFailures times in this turn — stop retrying and report to the user.",
                            toolName = tool.toolName,
                        )
                        try {
                            out.sendMessage(
                                "⛔ Auto-denied: <code>${TelegramHtmlRenderer.escape(tool.toolName)}</code> already failed ${recentFailures}× this turn. Telling the model to stop retrying.",
                                parseMode = PARSE_MODE_HTML,
                            )
                        } catch (_: Throwable) {}
                    }
                    continue
                }
                scope.launch { out.sendApprovalPrompt(tool) }
            }
            iteration++
            // Loop back; the next first { it != null } waits indefinitely for the
            // user's tap (which restarts generation via handleToolApproval).
        }
    }

    /** Posts the turn's final answer: into the placeholder when it fits, else as new messages. */
    suspend fun finish(convId: Uuid, placeholderId: Long?, turnBaseline: () -> Int, generationError: Throwable?) {
        val room = chatService.getConversationFlow(convId).value.roomMode.isRoom
        if (room) {
            // A room: what is left of its replies, each its own message, then its reactions.
            postRoomReplies(convId, placeholderId, roomReplies(convId, turnBaseline()), roundOver = true)
            if (roomPosted.isNotEmpty()) {
                android.util.Log.i(TAG, "handleIncoming: room posted ${roomPosted.size} replies")
                settleRoomReactions(convId)
                return
            }
        }
        val finalReply = if (room) "" else renderAssistantStream(convId, finalizing = true, turnBaseline())
        android.util.Log.i(TAG, "handleIncoming: finalizing ${finalReply.length} chars")

        val quietRoom = finalReply.isBlank() && room && generationError == null
        when {
            quietRoom -> {
                // A room where everyone passed or only reacted (or "thanks" got a heart).
                val note = "👍"
                try {
                    if (placeholderId != null) out.editMessageText(placeholderId, note) else out.sendMessage(note)
                } catch (e: Throwable) {
                    android.util.Log.w(TAG, "room: quiet-round note failed", e)
                }
            }
            finalReply.isBlank() -> {
                // The model called tool(s) but emitted no final user-facing text. We try
                // to RESCUE useful artifacts before falling back to a textual hint:
                //   - take_screenshot / take_photo wrote a file the user almost certainly
                //     wanted to see — auto-send the photo to Telegram with a caption that
                //     makes the rescue obvious. Without this, "show me the screenshot"
                //     produces a take_screenshot call but no telegram_send_photo and the
                //     user just sees "(model didn't reply)" — burying the file they asked
                //     for behind a generic fallback string.
                android.util.Log.i(
                    TAG,
                    "handleIncoming: empty final reply (model finished with no text after tool calls)",
                )
                val rescued = out.rescueImageFromTurn(convId, turnBaseline())
                if (!rescued) {
                    // If generation actually threw (provider 4xx, network error, hardline
                    // block, etc.), surface the cause to the user instead of the generic
                    // "no reply" hint. Most provider errors include a clear message body
                    // like "this model does not support image input" — which is exactly
                    // what the user needs to act on (switch model, drop attachment, etc.).
                    val fallback = generationError?.let { e ->
                        val msg = e.message?.takeIf { it.isNotBlank() } ?: e::class.simpleName ?: "unknown error"
                        // Cap to leave room for the prefix and not blow Telegram's 4096
                        // limit on an unbounded provider-error blob.
                        val capped = if (msg.length <= 600) msg else msg.take(600) + "…"
                        "⚠️ Generation failed: $capped"
                    } ?: "(model called tools but didn't reply — try saying \"continue\", switch model with /model, or reset with /new)"
                    if (placeholderId != null) {
                        try { out.editMessageText(placeholderId, fallback) } catch (_: Throwable) {}
                    } else {
                        try { out.sendMessage(fallback) } catch (_: Throwable) {}
                    }
                } else if (placeholderId != null) {
                    // We rescued the photo into a fresh Telegram message — clean up the
                    // placeholder so the chat doesn't show a leftover "thinking…" line.
                    try { out.deleteMessage(placeholderId) } catch (_: Throwable) {}
                }
            }
            placeholderId != null && finalReply.length <= MAX_CHARS &&
                me.rerere.rikkahub.data.telegram.TelegramStreamSignal.count(convId.toString()) == 0 -> {
                // Final fits in one message AND no screenshots streamed this turn; just edit
                // the placeholder one last time (it's still the newest message).
                out.editPlaceholderHtml(placeholderId, finalReply)
            }
            else -> {
                // Either the reply overflowed one message, OR screenshots were auto-streamed
                // during the turn. In the screenshot case the placeholder is now buried ABOVE
                // the photos, so editing it would leave the answer where the user has to scroll
                // up past every screenshot to read it. Drop the placeholder and post the final
                // answer as a fresh message at the BOTTOM, below the photos (the Hermes
                // "deliver the final response as a new message" behaviour).
                // Final reply overflowed Telegram's per-message limit. Drop the placeholder
                // (delete or fold it into the first chunk) and send chunked.
                if (placeholderId != null) {
                    try { out.deleteMessage(placeholderId) } catch (_: Throwable) {}
                }
                out.sendChunked(finalReply)
            }
        }
    }

    /**
     * Render the latest assistant turn for Telegram display. Combines text content with a
     * compact tool-call summary so the user can see what the bot ran end-to-end. Used both
     * for the periodic live edit and for the final send.
     *
     * `baselineMessageCount` is where this turn's messages start in `currentMessages`. Only
     * assistant messages at or beyond it count, which keeps the previous turn's reply out of
     * this turn's placeholder before the new generation appends its first chunk.
     */
    internal fun renderAssistantStream(
        convId: Uuid,
        finalizing: Boolean,
        baselineMessageCount: Int,
    ): String {
        // Read from the LIVE in-memory state, not the persisted DB row. The DB only gets
        // updated when generation finishes (or at occasional checkpoints), so reading via
        // conversationRepo.getConversationById here meant every live edit saw the same
        // pre-generation snapshot, the "blank or unchanged" guard skipped the edit, and
        // the placeholder only updated once at the end. The StateFlow exposed by
        // ChatService is the same source the in-app chat already streams from.
        val conv = chatService.getConversationFlow(convId).value
        val turnMessages = turnMessagesOf(conv.currentMessages, baselineMessageCount)
        val lastAssistant = turnMessages.lastOrNull { it.role == MessageRole.ASSISTANT }
            ?: return ""
        // Markdown is preserved here — TelegramHtmlRenderer further down the pipeline
        // converts it to Telegram-flavoured HTML. Stripping markdown locally would defeat
        // bold / italic / code rendering.
        // Citation chips become numbered references plus real links, not dead "citation,host" anchors.
        val text = me.rerere.rikkahub.ui.components.message.cleanShareText(
            assistantTextOf(lastAssistant),
            turnMessages.flatMap { it.parts },
        ).trim()
        val toolSummary = assistantToolSummary(lastAssistant)
        val streamMarker = if (!finalizing && text.isNotEmpty()) " $STREAM_TICK" else ""
        val tokenFooter = if (finalizing) tokenUsageFooter(
            lastAssistant,
            settingsStore.settingsFlow.value.displaySetting.showTokenUsage,
        ) else ""
        return buildString {
            if (toolSummary.isNotEmpty()) {
                append(toolSummary)
                if (text.isNotEmpty()) append("\n\n")
            }
            if (text.isNotEmpty()) append(text)
            if (streamMarker.isNotEmpty()) append(streamMarker)
            if (tokenFooter.isNotEmpty()) {
                append("\n\n")
                append(tokenFooter)
            }
        }.trimEnd()
    }

    /**
     * A room's turn while it runs (B6): each reply goes out as its own message the moment it is
     * done; until the first one has, the placeholder shows the reply being written.
     */
    private suspend fun relayRoom(convId: Uuid, placeholderId: Long?, ready: () -> Boolean, turnBaseline: () -> Int) {
        var lastShown = ""
        var lastEditAtMs = 0L
        while (kotlinx.coroutines.currentCoroutineContext()[Job]?.isActive == true) {
            delay(ROOM_POLL_MS)
            if (!ready()) continue
            val replies = roomReplies(convId, turnBaseline())
            postRoomReplies(convId, placeholderId, replies, roundOver = false)
            if (placeholderId == null || placeholderUsed) continue
            val writing = TelegramRoomRelay.preview(replies, roomPosted.keys) ?: continue
            val shown = TelegramRoomRelay.format(writing.name, writing.text)
            if (shown == lastShown || System.currentTimeMillis() - lastEditAtMs < STREAM_EDIT_INTERVAL_MS) continue
            if (liveEdit(placeholderId, "$shown $STREAM_TICK")) {
                lastShown = shown
                lastEditAtMs = System.currentTimeMillis()
            }
        }
    }

    /** This turn's room replies, as [TelegramRoomRelay] reads them. */
    private fun roomReplies(convId: Uuid, baselineMessageCount: Int): List<TelegramRoomRelay.Reply> {
        val conv = chatService.getConversationFlow(convId).value
        return TelegramRoomRelay.replies(
            turn = turnMessagesOf(conv.currentMessages, baselineMessageCount),
            presence = chatService.roomPresenceFlow(convId).value,
            host = conv.roomHostId ?: conv.assistantId,
            names = memberNames(),
        )
    }

    private fun memberNames(): Map<Uuid, String> =
        settingsStore.settingsFlow.value.assistants.associate { it.id to it.name }

    /** Posts the replies that are done (everything left once [roundOver]), in order, each under its name. */
    private suspend fun postRoomReplies(
        convId: Uuid,
        placeholderId: Long?,
        replies: List<TelegramRoomRelay.Reply>,
        roundOver: Boolean,
    ) {
        for (reply in TelegramRoomRelay.toPost(replies, roomPosted.keys, roundOver)) {
            // Never cut off halfway: a reply sent but not recorded would go out a second time.
            withContext(NonCancellable) {
                roomPosted[reply.id] = postRoomReply(convId, placeholderId, TelegramRoomRelay.format(reply.name, reply.text))
            }
        }
    }

    /**
     * One reply out: into the placeholder while it is free and the reply fits (the first reply,
     * the host's in a lead-first round), else as new messages through the bot's usual chunked send.
     * Only the turn's first message sits under the owner's. Returns its Telegram id.
     */
    private suspend fun postRoomReply(convId: Uuid, placeholderId: Long?, text: String): Long? {
        val first = roomPosted.isEmpty()
        if (placeholderId != null && !placeholderUsed) {
            placeholderUsed = true
            if (text.length <= MAX_CHARS && me.rerere.rikkahub.data.telegram.TelegramStreamSignal.count(convId.toString()) == 0) {
                out.editPlaceholderHtml(placeholderId, text)
                return placeholderId
            }
            try { out.deleteMessage(placeholderId) } catch (_: Throwable) {}
        }
        return try {
            out.sendChunked(text, replyToOwner = first)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            android.util.Log.w(TAG, "room: reply send failed", e)
            null
        }
    }

    /** The members' emoji on the round's replies: a Telegram reaction where one fits, else one short line. */
    private suspend fun settleRoomReactions(convId: Uuid) {
        val messages = chatService.getConversationFlow(convId).value.currentMessages.associateBy { it.id }
        val names = memberNames()
        val targets = roomPosted.mapNotNull { (id, telegramId) ->
            messages[id]?.let { TelegramRoomRelay.Target(telegramId, TelegramRoomRelay.reactionsOn(it, names)) }
        }
        val line = TelegramRoomRelay.settleReactions(targets) { messageId, emoji -> out.setReaction(messageId, emoji) } ?: return
        try {
            out.sendMessage(line)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            android.util.Log.w(TAG, "room: reactions line failed", e)
        }
    }

    /** One live edit of the placeholder: HTML, falling back to plain text. True when Telegram took it. */
    private suspend fun liveEdit(placeholderId: Long, rendered: String): Boolean {
        val capped = TelegramHtmlRenderer.render(truncateForLiveEdit(rendered, MAX_CHARS))
        return try {
            out.editMessageText(placeholderId, capped, parseMode = PARSE_MODE_HTML)
        } catch (_: Throwable) {
            try {
                out.editMessageText(placeholderId, TelegramHtmlRenderer.stripHtml(capped), parseMode = null)
            } catch (_: Throwable) { false }
        }
    }

    /**
     * Scans this turn's executed calls of [toolName] (from [baselineMessageCount] on) and
     * counts the ones whose first text output is an error envelope (a JSON "error" key) or
     * starts with "error". Feeds the retry circuit breaker before the next approval prompt.
     */
    internal fun recentFailedRunsOf(
        convId: Uuid,
        toolName: String,
        baselineMessageCount: Int,
    ): Int {
        val conv = chatService.getConversationFlow(convId).value
        val assistantTools = turnMessagesOf(conv.currentMessages, baselineMessageCount)
            .flatMap { it.parts.filterIsInstance<UIMessagePart.Tool>() }
            .filter { it.toolName == toolName && it.isExecuted }
        var failures = 0
        for (t in assistantTools) {
            val outText = t.output.filterIsInstance<UIMessagePart.Text>()
                .joinToString("") { it.text }.trim()
            if (outText.isEmpty()) continue
            val isError = runCatching {
                val obj = kotlinx.serialization.json.Json.parseToJsonElement(outText)
                    as? kotlinx.serialization.json.JsonObject
                obj?.containsKey("error") == true
            }.getOrDefault(false) || outText.startsWith("{\"error\"") || outText.startsWith("error", ignoreCase = true)
            if (isError) failures++
        }
        return failures
    }

    /**
     * This turn's messages: from its own message at [baselineMessageCount] up to the next owner
     * message. A message sent in the app while the bot answered starts its own turn there; its
     * reply and its tool calls are not this turn's, and used to be posted (or put up for
     * approval) in Telegram as if they were.
     */
    private fun turnMessagesOf(messages: List<UIMessage>, baselineMessageCount: Int): List<UIMessage> {
        val after = messages.drop(baselineMessageCount)
        // An aside's line (written into a room waiting on an approval) is not a new turn.
        val next = after.withIndex().indexOfFirst { (i, m) -> i > 0 && me.rerere.rikkahub.room.RoomAside.opensRound(m) }
        return if (next > 0) after.take(next) else after
    }

    private fun assistantTextOf(m: UIMessage): String =
        m.parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }

    /**
     * Truncate a streaming render to fit Telegram's per-message char cap, while keeping the
     * markdown well-formed enough for the HTML renderer downstream:
     *  - Prefer cutting at the last newline within the trailing 400 chars before the cap,
     *    so we don't slice through a word or a tag.
     *  - If the cut leaves an odd number of triple-backtick fences, append "\n```" to close
     *    the open fence — otherwise the renderer treats the rest of the message as a code
     *    block, which then falls back to plain text on Telegram's parse.
     *  - Always append "…" to signal truncation to the user.
     */
    private fun truncateForLiveEdit(s: String, max: Int): String {
        if (s.length <= max) return s
        val window = 400
        val hardCut = max - 4   // headroom for "…" and a possible "\n```"
        val searchFrom = (hardCut - window).coerceAtLeast(0)
        val nl = s.lastIndexOf('\n', hardCut).let { if (it >= searchFrom) it else hardCut }
        var sub = s.substring(0, nl)
        // If we sit inside an unclosed ``` fence, close it so HTML render stays valid.
        val fenceCount = Regex("```").findAll(sub).count()
        if (fenceCount % 2 == 1) sub += "\n```"
        return "$sub\n…"
    }
}
