package me.rerere.rikkahub.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Modality
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.db.entity.TelegramChatEntity
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.withAssistantModel
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.TelegramChatRepository
import me.rerere.rikkahub.data.telegram.AttachmentKind
import me.rerere.rikkahub.data.telegram.TelegramApiException
import me.rerere.rikkahub.data.telegram.TelegramBotClient
import me.rerere.rikkahub.data.telegram.TELEGRAM_LONG_POLL_SEC
import me.rerere.rikkahub.data.telegram.TelegramBotPreferences
import me.rerere.rikkahub.data.telegram.TelegramCallbackQuery
import me.rerere.rikkahub.data.telegram.TelegramHtmlRenderer
import me.rerere.rikkahub.data.telegram.TelegramIncomingMessage
import me.rerere.rikkahub.data.telegram.TelegramMyChatMember
import me.rerere.rikkahub.data.telegram.parseCallbackQuery
import me.rerere.rikkahub.data.telegram.parseIncoming
import me.rerere.rikkahub.data.telegram.parseMyChatMember
import me.rerere.rikkahub.data.telegram.RecentUpdateIds
import me.rerere.rikkahub.data.telegram.takeNewUpdates
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkahub.utils.cancelNotification
import me.rerere.rikkahub.utils.sendNotification
import org.koin.android.ext.android.inject

/**
 * Foreground service that long-polls Telegram for incoming messages and routes them into the
 * existing chat pipeline so the LLM can reply, with full tool-calling.
 *
 * Outbound: TelegramTool (LLM-callable) + this service's outbound helpers exposed via the
 * shared singleton client.
 *
 * Lifecycle: started by TelegramTool's enable_telegram_bot, stopped by disable_telegram_bot,
 * also re-started after device boot via CronBootReceiver if config.enabled was true.
 */
class TelegramBotService : Service() {

    // The DI-injected dependencies are `internal` (not `private`) because the command
    // handler extension functions in TelegramCommandHandlers.kt access them. Module-private
    // is the same practical scope — only :app classes can resolve TelegramBotService, and
    // it's Koin-managed there.
    internal val prefs: TelegramBotPreferences by inject()
    internal val client: TelegramBotClient by inject()
    internal val chatService: ChatService by inject()
    internal val conversationRepo: ConversationRepository by inject()
    internal val chatRepo: TelegramChatRepository by inject()
    internal val settingsStore: SettingsStore by inject()
    internal val doctorChecks: me.rerere.rikkahub.ui.pages.setting.doctor.DoctorChecks by inject()
    internal val agentRunRepo: me.rerere.rikkahub.data.agentrun.AgentRunRepository by inject()
    // A document he sends is kept in the chat's own files and read like a composer attachment.
    private val filesManager: me.rerere.rikkahub.data.files.FilesManager by inject()
    // Phase 24 — shared long-poll stall tracker. The poll loop stamps it on every
    // getUpdates; the stall checker reads it; DoctorChecks reads it.
    private val pollStallTracker: me.rerere.rikkahub.data.telegram.TelegramPollStallTracker by inject()
    // His own voice notes are transcribed with his OpenAI, Groq or Gemini provider (no Termux needed).
    private val providerManager: me.rerere.ai.provider.ProviderManager by inject()
    private val okHttpClient: okhttp3.OkHttpClient by inject()
    private val transcriber by lazy {
        me.rerere.rikkahub.data.ai.transcribe.CloudTranscriber(
            applicationContext, { settingsStore.settingsFlow.value.providers }, okHttpClient, providerManager,
        )
    }

    /**
     * His own voice note's transcript: the transcribe_audio_file path, so whisper in Termux goes
     * first when the chat's assistant has the Termux toggle on and whisper is ready, and his
     * OpenAI, Groq or Gemini provider otherwise (or when whisper is not set up or gives up). The
     * audio stays on the phone when whisper can do it. A test replaces it.
     */
    internal var voiceTranscriber: suspend (file: java.io.File, conversationId: String, termuxEnabled: Boolean) -> me.rerere.rikkahub.data.ai.transcribe.TranscribeOutcome =
        { file, conversationId, termuxEnabled ->
            transcribeVoiceNote(
                me.rerere.rikkahub.data.ai.tools.local.transcribeAudioFileTool(
                    applicationContext,
                    termuxEnabled = termuxEnabled,
                    transcriber = transcriber,
                    invocationContext = me.rerere.rikkahub.data.ai.tools.ToolInvocationContext(callerConversationId = conversationId),
                ),
                file,
            )
        }

    /** The chat's model takes audio in (Gemini, by key or sign-in), so someone else's voice note can go to it as it is. */
    private suspend fun chatModelHearsAudio(chatId: Long): Boolean {
        val s = settingsStore.settingsFlow.value
        val assistant = assistantForChat(chatId, s)
        val model = s.findModelById(assistant.chatModelId ?: s.chatModelId) ?: return false
        val provider = model.findProvider(s.providers) ?: return false
        return chatModelHearsAudio(model, provider)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Messages accepted for a turn not yet finished (see TelegramLostTurns). */
    private val lostTurns by lazy { me.rerere.rikkahub.data.telegram.TelegramLostTurns(applicationContext) }
    private val serviceCreatedAtMs = System.currentTimeMillis()
    private val lostTurnsReported = java.util.concurrent.atomic.AtomicBoolean(false)
    private var pollJob: Job? = null
    private var externalGenPumpJob: Job? = null
    // Phase 24 — the periodic poll-stall checker coroutine. Launched alongside the poll
    // loop in onStartCommand, cancelled with the service scope.
    private var pollStallCheckerJob: Job? = null

    /** The "can't reach Telegram" notice is up for the current outage (posted once). */
    private val unreachableNoticeUp = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * getUpdates 409s in a row: something else (a webhook, another copy of the app, another
     * tool with the same token) has the bot's update stream. A real answer resets it; it lives
     * on the service so a recycled poll loop keeps counting.
     */
    private val conflictsInARow = java.util.concurrent.atomic.AtomicInteger(0)

    /** Update ids already handed out, so a re-delivered batch is not answered twice. */
    private val recentUpdateIds = RecentUpdateIds(256)

    /**
     * Album pieces and split texts, held a moment so each reaches the agent as one message. Each
     * piece is on record as accepted from the moment it is held ([recordAccepted]); the merged
     * message carries its first piece's record, so the others are cleared as it goes out, and
     * [handleIncoming] clears that one when it deals with the message (a kill before that leaves
     * it to be reported).
     */
    internal val inboundBatcher = TelegramInboundBatcher(scope) { cfg, merged, pieces ->
        clearAccepted(merged.chatId, pieces.map { it.messageId }.filter { it != merged.messageId })
        runIncoming(cfg, merged)
    }

    /**
     * What an earlier run of the bot (before [startedAtMs]) accepted and never dealt with was lost
     * to a kill: one notice in each chat, saying how many, in reply to the first of them.
     */
    internal suspend fun reportLostMessages(startedAtMs: Long) {
        me.rerere.rikkahub.data.telegram.reportLostTurns(lostTurns, startedAtMs = startedAtMs) { chatId, lost ->
            val text = resources.getQuantityString(R.plurals.telegram_lost_messages, lost.size, lost.size)
            runCatching { client.sendMessage(chatId = chatId, text = text, replyToMessageId = lost.first().messageId) }
                .onFailure { android.util.Log.w(TAG, "lost-message notice as a reply failed in chat $chatId", it) }
                // The message itself may be gone: the notice still goes, without the reply.
                .recoverCatching { client.sendMessage(chatId = chatId, text = text) }
                .onFailure { android.util.Log.w(TAG, "lost-message notice failed in chat $chatId", it) }
                .isSuccess
        }
    }

    /** [m] is accepted from now on: a kill before it is dealt with is owned up to at the next start. */
    private fun recordAccepted(m: TelegramIncomingMessage) {
        val record = me.rerere.rikkahub.data.telegram.TelegramLostTurns.Pending(m.chatId, m.messageId, m.updateId, System.currentTimeMillis())
        try {
            lostTurns.begin(record)
        } catch (e: Exception) {
            android.util.Log.w(TAG, "accepted message ${m.messageId} not recorded", e)
        }
    }

    /** Those messages of [chatId] were dealt with; done even as the caller is cancelled. */
    private suspend fun clearAccepted(chatId: Long, messageIds: List<Long>) {
        if (messageIds.isEmpty()) return
        withContext(NonCancellable + Dispatchers.IO) {
            try {
                lostTurns.endAll(chatId, messageIds)
            } catch (e: Exception) {
                android.util.Log.w(TAG, "dealt-with messages $messageIds not cleared", e)
            }
        }
    }

    /**
     * Follow-ups waiting for their chat's running turn to finish ([handleIncoming]), by coroutine,
     * with the update each came in, so a /stop or /new drops only what came before it
     * ([dropQueuedTurns]).
     */
    private val queuedTurns = PendingTurns()

    private fun markQueued(chatId: Long, job: Job, updateId: Long) = queuedTurns.mark(chatId, job, updateId)

    private fun unmarkQueued(chatId: Long, job: Job?) = queuedTurns.unmark(chatId, job)

    /**
     * Per-chat serialization for non-built-in messages. The poll loop launches each
     * inbound message in its own coroutine (so it can return to getUpdates immediately
     * and pick up /stop while a long generation is in flight), but two LLM round-trips
     * for the same chat must NOT interleave. Built-in slash commands skip this mutex
     * entirely so /stop and /new run the moment they arrive.
     */
    private val chatMutexes = java.util.concurrent.ConcurrentHashMap<Long, Mutex>()
    internal fun mutexFor(chatId: Long): Mutex = chatMutexes.getOrPut(chatId) { Mutex() }

    /** Phase 7.4 - per-chat inbound burst limiter (see [InboundRateLimiter]). */
    @Volatile
    internal var inboundRateLimiter = InboundRateLimiter()

    /**
     * Per-toolCallId mutex used to serialise inline-keyboard tap callbacks for the SAME
     * approval prompt. Without this, two whitelisted users tapping different scope
     * buttons on the same prompt within ~50ms each pass the `tool.isPending` check
     * (a snapshot read) and both call handleToolApproval; the second cancel()
     * interrupts the first's resume coroutine and the recorded scope can flip silently.
     */
    private val approvalMutexes = java.util.concurrent.ConcurrentHashMap<String, Mutex>()
    private fun approvalMutexFor(toolCallId: String): Mutex =
        approvalMutexes.getOrPut(toolCallId) { Mutex() }

    /**
     * Tracks the active handleLlmTurn coroutine per chat so /stop and /new can cancel it
     * directly. Without this, a stop/reset cancels the ChatService generation job but
     * the handleLlmTurn loop stays parked on `getGenerationJobStateFlow(...).first { it != null }`
     * waiting forever for a generation that won't come — holding the per-chat mutex —
     * so every subsequent message bounces off `tryLock` with "previous turn waiting".
     * Recovery used to require force-stopping the app.
     */
    internal val turnJobs = java.util.concurrent.ConcurrentHashMap<Long, Job>()

    /**
     * A running turn as a /stop or /new needs it: the update its message came in, when it took the
     * chat, the conversation it answers in once it has looked it up, and the ticket its message goes
     * into that conversation with (made when it takes the chat, so a command can always tell whether
     * the message has started).
     */
    internal class RunningTurn(val updateId: Long, val startedAtMs: Long) {
        val ticket = TurnTicket()

        @Volatile
        var conversationId: Uuid? = null
    }

    /** Each running turn's [RunningTurn] ([turnJobs]'s jobs). */
    private val runningTurns = java.util.concurrent.ConcurrentHashMap<Job, RunningTurn>()

    /**
     * [chatId]'s running turn when its message came before update [before] (a /stop or /new), taken
     * off [turnJobs] to be cancelled; null when none runs or the one running came after it. Taken
     * BEFORE the command stops the generation: stopping it frees the chat, and the follow-up kept for
     * after the command becomes the running turn, which the command must not cancel.
     */
    internal fun takeTurnBefore(chatId: Long, before: Long): Job? {
        val job = turnJobs[chatId] ?: return null
        if ((runningTurns[job]?.updateId ?: Long.MIN_VALUE) >= before) return null
        return job.takeIf { turnJobs.remove(chatId, it) }
    }

    /**
     * [chatId]'s running turn when its message came at or after update [from]: a backlog where the
     * message sent after a /stop or /new already runs. Null when none runs, or the one running came
     * before the command (it is the command's to stop).
     */
    internal fun turnAfter(chatId: Long, from: Long): RunningTurn? =
        turnJobs[chatId]?.let { runningTurns[it] }?.takeIf { it.updateId >= from }

    /** The conversation [turnJob]'s turn answers in, once it has looked it up. */
    internal fun conversationOf(turnJob: Job): Uuid? = runningTurns[turnJob]?.conversationId

    /**
     * Per chat: a turn looking up its conversation and a /new unbinding the chat never interleave, so
     * a turn either has the old conversation before the /new looks (and the /new knows it) or finds
     * the chat unbound and starts a fresh one.
     */
    private val bindingLocks = java.util.concurrent.ConcurrentHashMap<Long, Mutex>()
    internal fun bindingLockFor(chatId: Long): Mutex = bindingLocks.getOrPut(chatId) { Mutex() }

    /**
     * What a /new left behind in [conversationId], the conversation it unbound while [turn] (the
     * message sent after it, a backlog that won the race) still ran there ([handleResetCommand]). That
     * message and the helpers it starts go on there with no chat bound to it; the next /stop in the
     * chat stops them ([stopStranded]), so it never says "Nothing to stop" over a helper still running.
     * Once that turn has ended ([endedAtMs]) the conversation is his again (he may go on in it in the
     * app): only the helpers the turn started are this chat's to stop, never his reply there.
     */
    internal class Stranded(val conversationId: Uuid, val turn: RunningTurn) {
        @Volatile
        var endedAtMs: Long? = null
    }

    /** Per chat: what a /new left behind ([Stranded]). */
    internal val strandedConversations = java.util.concurrent.ConcurrentHashMap<Long, Stranded>()

    /**
     * Records that a /new left [turn] running in [conversationId] for [chatId] ([Stranded]). A turn
     * that ended since the /new found it marked nothing (its record was not there yet): it is marked
     * ended here. The turn's own end ([handleIncoming]) drops it from [runningTurns] before it looks
     * for the record, so one of the two always sees the other.
     */
    internal fun recordStranded(chatId: Long, conversationId: Uuid, turn: RunningTurn) {
        val stranded = Stranded(conversationId, turn)
        strandedConversations[chatId] = stranded
        if (runningTurns.values.none { it === turn }) stranded.endedAtMs = System.currentTimeMillis()
    }

    /**
     * Stops what a /new left behind for [chatId] ([Stranded]) unless it is in [except] (the
     * conversation the /stop stops anyway) or it is [later]'s (the message sent after this /stop: its
     * turn and helpers go on, and the record stays for the next /stop). While that turn runs: its
     * conversation, generation and helpers. Once it has ended: only the helpers it started, between
     * its start and its end. True when anything was running.
     */
    internal suspend fun stopStranded(chatId: Long, except: Uuid?, later: RunningTurn? = null): Boolean {
        val stranded = strandedConversations[chatId] ?: return false
        if (later != null && stranded.turn === later) return false
        strandedConversations.remove(chatId, stranded)
        if (stranded.conversationId == except) return false
        val endedAtMs = stranded.endedAtMs
            ?: return runCatching { chatService.stopGeneration(stranded.conversationId, aheadOf = null) }
                .onFailure { android.util.Log.w(TAG, "stopStranded: stopping ${stranded.conversationId} failed", it) }
                .getOrDefault(false)
        return runCatching {
            org.koin.java.KoinJavaComponent.getKoin().get<me.rerere.rikkahub.subagent.SubAgentRegistry>()
                .cancelAllForParent(stranded.conversationId.toString(), startedBeforeMs = endedAtMs, startedFromMs = stranded.turn.startedAtMs)
        }.onFailure { android.util.Log.w(TAG, "stopStranded: the helpers of ${stranded.conversationId} were not stopped", it) }
            .getOrDefault(0) > 0
    }

    /**
     * What a /stop or /new stops in [convId] when the turn running answers a message sent after the
     * command ([later], a backlog): what runs ahead of that message (a generation it waits behind) and
     * every helper started before the turn took the chat. The turn itself, and what it started, go
     * on. Someone else's chat on a shared conversation stops nothing of it here ([ownTurnOnly], when
     * the caller counted it before unbinding the chat). Returns whether anything was stopped.
     */
    internal suspend fun stopAheadOf(chatId: Long, convId: Uuid, later: RunningTurn, ownTurnOnly: Boolean? = null): Boolean {
        if (ownTurnOnly ?: stopsOwnTurnOnly(chatId, convId)) return false
        val generation = chatService.stopGeneration(convId, aheadOf = later.ticket)
        val helpers = runCatching {
            org.koin.java.KoinJavaComponent.getKoin()
                .get<me.rerere.rikkahub.subagent.SubAgentRegistry>()
                .cancelAllForParent(convId.toString(), startedBeforeMs = later.startedAtMs)
        }.onFailure { android.util.Log.w(TAG, "stopAheadOf: sub-agent cascade failed", it) }.getOrDefault(0)
        return generation || helpers > 0
    }

    /**
     * Conversations whose generation pump is currently being driven by an active
     * [handleIncoming] (i.e. a real Telegram-incoming-message turn). Used by the external
     * generation-done listener to AVOID double-pumping: when handleIncoming finishes a
     * turn, it streams the final text to Telegram itself, so the listener must skip.
     *
     * The listener fires for the OTHER case: a generation that wasn't kicked off by an
     * inbound Telegram message — e.g. the [SubAgentEngine.notifyParentIfBackground] wake
     * message, where a sub-agent finished and posted a synthetic user message into the
     * parent's conversation. Without this listener, the parent's LLM responds silently
     * to the wake — its reply lands in the in-app chat history but never reaches Telegram.
     */
    private val activeHandleIncomingConvs: java.util.concurrent.ConcurrentHashMap.KeySetView<Uuid, Boolean> =
        java.util.concurrent.ConcurrentHashMap.newKeySet<Uuid>()

    /**
     * Deferred-removal jobs for [activeHandleIncomingConvs]. When [handleIncoming] exits,
     * the set entry stays for [ACTIVE_INCOMING_LINGER_MS] so the external generation-done
     * pump still sees the conv as "Telegram-pumped right now" and skips it.
     *
     * Why the linger: [chatService.sendMessage]'s launch block emits to
     * [chatService.generationDoneFlow] BEFORE the launch block exits, but the pump's
     * `collect { }` lambda runs on a separate coroutine. There is a tiny window where
     * [handleIncoming] can return + run its finally (remove from activeHandleIncomingConvs)
     * BEFORE the pump's lambda processes the emit — typically observed on very fast
     * generations (sub-second), where handleIncoming's final Telegram edit + cleanup
     * race past the pump's scheduling latency. Without the linger the pump then sees
     * the conv as not-actively-pumped and sends a duplicate copy of the assistant text
     * to Telegram (visible to the user as the same reply landing twice in a row).
     *
     * A new handleIncoming for the same chat cancels any pending removal so the entry
     * doesn't get dropped mid-turn.
     */
    private val pendingActiveIncomingRemovals: java.util.concurrent.ConcurrentHashMap<Uuid, Job> =
        java.util.concurrent.ConcurrentHashMap<Uuid, Job>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        // Do NOT call startForeground here. Android 12+ ForegroundServiceStartNotAllowedException
        // will fire on any auto-revive (START_STICKY / process restart / etc.) because the
        // foreground "ticket" only exists when the service was explicitly started via
        // startForegroundService() from a user-engaged context. We promote in onStartCommand.
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            startInForeground()
        } catch (e: Throwable) {
            // Most likely on Android 12+ ForegroundServiceStartNotAllowedException after
            // process revive without a fresh foreground ticket, OR SecurityException on
            // Android 14+ if the FOREGROUND_SERVICE_<TYPE> permission isn't declared.
            // Either way: log loudly so we don't fail silently again, then stop.
            android.util.Log.e("TelegramBotService", "startForeground failed; service will not run", e)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (pollJob?.isActive != true) {
            pollJob = scope.launch {
                // A proxy changed while the bot was stopped applies from this start.
                client.reloadProxy()
                pollLoop()
            }
        }
        // Phase 24 — launch the poll-stall checker as a child of the service scope (so it
        // is auto-cancelled on FGS teardown). It periodically asks the tracker whether
        // getUpdates has gone silent inside a still-live FGS; on a stall it recycles JUST
        // the poll loop (not the service). GUARDED like externalGenPumpJob below — every
        // onStartCommand would otherwise spawn a duplicate checker.
        if (pollStallCheckerJob?.isActive != true) {
            // A notice left by an earlier run (killed before a poll answered) has no checker to clear it.
            clearUnreachableNotice()
            clearConflictNotice()
            pollStallTracker.startRun()  // fresh baseline so the checker doesn't fire on stale state
            val checker = TelegramPollStallChecker(
                tracker = pollStallTracker,
                restartPollLoop = ::restartPollLoop,
                onEscalate = ::escalatePollStall,
                isNetworkUsable = { telegramNetworkUsable(this) },
                onRecovered = ::onPollRecovered,
            )
            pollStallCheckerJob = scope.launch { checker.monitor() }
        }
        // Refresh the slash-command menu Telegram shows users every time the bot starts
        // (and any time the BUILT_IN_COMMANDS list changes between releases). Idempotent
        // and cheap; failures are logged but not fatal.
        scope.launch { registerBuiltInCommandsWithTelegram() }
        // External generation-done pump: when a chat-mapped conversation finishes a
        // generation that wasn't kicked off by handleIncoming (e.g. a sub-agent wake), push
        // the assistant's reply text to Telegram so the user sees it without polling.
        // GUARDED — onStartCommand runs many times in a session (service revive, APK
        // reinstall during dev, bot re-toggle). Without this guard, every call spawns a
        // fresh listener; each generationDoneFlow emit triggers ALL listeners; the chat
        // gets N duplicate replies for one sub-agent wake.
        if (externalGenPumpJob?.isActive != true) {
            externalGenPumpJob = scope.launch { listenForExternalGenerationCompletions() }
        }
        // Messages an earlier run accepted (held, waiting their turn or being answered) and never
        // dealt with were lost to a kill: say so once in each chat, with how many, once per start.
        if (lostTurnsReported.compareAndSet(false, true)) {
            scope.launch {
                try {
                    reportLostMessages(startedAtMs = serviceCreatedAtMs)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    android.util.Log.w(TAG, "lost-message notices failed", e)
                }
            }
        }
        isRunning = true
        // START_NOT_STICKY: don't auto-revive; revival without a fresh foreground ticket would
        // crash with the same exception. The boot receiver, AxonApp.onCreate, and the user
        // re-enable cover the legitimate restart paths.
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        clearUnreachableNotice()
        clearConflictNotice()
        scope.cancel()
        super.onDestroy()
    }

    private fun startInForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(NotificationChannel(
                CHANNEL_ID, "Telegram bot", NotificationManager.IMPORTANCE_LOW
            ))
        }
        val notif = buildForegroundNotification()
        // Android 14+ ties the runtime FGS type to the manifest declaration AND to a
        // hard daily-budget cap depending on the type. We previously used DATA_SYNC, which
        // caps at 6 hours/day per app — Telegram bot polling is intended to run
        // indefinitely, so we'd hit ForegroundServiceDidNotStopInTimeException. SPECIAL_USE
        // has no such cap (the manifest declares the subtype "long-running Telegram bot
        // long-poll loop") and is the correct flavor for app-specific long-running work
        // that doesn't fit any predefined Google category.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    /**
     * Build the foreground notification. If the strict whitelist has rejected at least one
     * sender, surface the most recent rejected sender_id in the body so the user has a way
     * to bootstrap an empty whitelist without spelunking through logcat.
     */
    private fun buildForegroundNotification(): android.app.Notification {
        val rejected = RejectedSenderLog.recent()
        val body = if (rejected.isNotEmpty()) {
            // Names, not just ids: a stranger messaging the bot during setup must not pass for him.
            getString(R.string.telegram_rejected_senders_notice, rejected.joinToString("; ") { it.label() })
        } else {
            "Routing inbound messages to Axon Agent"
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Telegram bot listening")
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setSmallIcon(R.drawable.ic_notif_telegram)
            .setOngoing(true)
            .build()
    }

    /** Re-render the notification in place. Cheap (single NotificationManager call). */
    private fun updateForegroundNotification() {
        try {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            nm.notify(NOTIF_ID, buildForegroundNotification())
        } catch (e: Throwable) {
            // Notifications can fail in restricted contexts (POST_NOTIFICATIONS revoked,
            // channel blocked); non-fatal, but log so a vanished notification leaves a trace.
            android.util.Log.w(TAG, "updateForegroundNotification failed", e)
        }
    }

    /**
     * Long-poll Telegram, dispatch messages, advance offset. No wake lock is held while a
     * poll waits (the socket read wakes the CPU when Telegram answers); after each answer a
     * short lock covers sending the next poll, and a longer one handing off updates
     * ([pollWakeLockMs]). Holding a lock through every wait kept the phone awake all night.
     */
    /**
     * His own private chat with the bot, after a restart: its owner channel came back from disk
     * (HeadlessConversations), OwnerDirectChats (in memory) did not, so a card waiting there was
     * refused as not present until his next message. Never a room (read from disk).
     */
    private suspend fun remarkOwnerDirectChat() {
        try {
            me.rerere.rikkahub.service.remarkOwnerDirectChat(prefs.current().ownerChatId(), chatRepo, conversationRepo)
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (e: Exception) {
            android.util.Log.w(TAG, "his own chat was not marked again after the restart", e)
        }
    }

    /** A tap or an answer from his own private chat (not a room) marks its conversation his again. */
    private suspend fun markIfOwnerDirectChat(chatId: Long, convId: Uuid) {
        val owner = try {
            prefs.current().ownerChatId()
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (e: Exception) {
            android.util.Log.w(TAG, "owner chat unknown; the chat is not marked", e)
            null
        }
        val isRoom = chatService.getConversationFlow(convId).value.roomMode.isRoom
        if (isOwnerDirectChat(chatId, owner, isRoom)) me.rerere.rikkahub.data.ai.memory.OwnerDirectChats.mark(convId)
    }

    private suspend fun pollLoop() {
        android.util.Log.i(TAG, "pollLoop: starting")
        remarkOwnerDirectChat()
        val pm = applicationContext.getSystemService(android.os.PowerManager::class.java)
        // Persisted offset survives process death: a cold start replays no more than
        // the updates that arrived in the gap. Without this, an OEM kill -> next boot
        // re-processes up to 24 h of cached updates (Telegram retains unconfirmed
        // server-side) and the bot replies to ancient messages.
        var offset = runCatching { prefs.lastOffset() }.getOrDefault(0L)
        android.util.Log.i(TAG, "pollLoop: starting at offset=$offset")
        var cycle = 0L
        // Exponential backoff state. Bumped on every transient error, reset on every
        // successful cycle. Without this, a brief network blip used to spin every 5s
        // forever; now we back off to a max of 2 minutes between retries.
        var consecutiveErrors = 0
        // Bot-token tracking: if `telegram_set_token` writes a new value mid-loop the
        // offset must reset (different bot, different update_id space). Without this,
        // the new bot starts at offset = old-bot's-last + 1 which is always large
        // enough that legitimate inbound updates get skipped.
        var lastTokenSeen: String? = null
        while (true) {
            val cfg = try { prefs.current() } catch (c: kotlinx.coroutines.CancellationException) {
                throw c
            } catch (e: Throwable) {
                android.util.Log.e(TAG, "pollLoop: prefs.current() failed", e); null
            }
            if (cfg == null || !cfg.isUsable) {
                android.util.Log.w(TAG, "pollLoop: cfg unusable (token_set=${cfg?.token?.isNotBlank()} enabled=${cfg?.enabled}); stopping")
                stopSelf(); return
            }
            if (lastTokenSeen != null && lastTokenSeen != cfg.token) {
                android.util.Log.i(TAG, "pollLoop: token changed; resetting offset")
                offset = 0L
                runCatching { prefs.setLastOffset(0L) }
                // A different bot has its own update ids: the old ones must not mask them.
                recentUpdateIds.clear()
                // And its own message ids: a /stop sent to the old bot must not end turns of the new one.
                turnEnders.clear()
                consecutiveErrors = 0
            }
            lastTokenSeen = cfg.token
            // No wake lock while the long poll waits: the polls run back to back, so a lock
            // per poll kept the CPU awake all night whenever the screen was off. The socket
            // read wakes the CPU when Telegram answers; only handling what arrived holds a
            // short lock (shouldHoldDispatchWakeLock).
            try {
                cycle++
                // 50 s (Telegram's maximum): about 40% fewer wake-ups than 30 s for the same latency.
                val updates = client.getUpdates(offset, TELEGRAM_LONG_POLL_SEC)
                val holdMs = pollWakeLockMs(pm?.isInteractive, updates.size)
                if (holdMs > 0L) {
                    pm?.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "rikkahub:telegram_dispatch")
                        ?.apply { setReferenceCounted(false) }
                        ?.acquire(holdMs)
                }
                // Phase 24 — stamp the stall tracker on every successful getUpdates round-
                // trip (success OR empty result). A long-poll that returns at all — even
                // with zero updates — proves the loop is alive; the stall checker only
                // fires when this stamp goes stale for >90s.
                pollStallTracker.markUpdate()
                // The update stream is the bot's again: a conflict notice that went up comes down.
                if (clearsConflictNotice(conflictsInARow.getAndSet(0))) cancelNotification(CONFLICT_NOTICE_ID)
                if (cycle <= 2 || updates.isNotEmpty()) {
                    android.util.Log.i(TAG, "pollLoop: cycle=$cycle offset=$offset updates=${updates.size}")
                }
                // The long poll can sit for up to a minute and a half, and `cfg` was read before it.
                // Judge these updates against the whitelist as it is NOW: someone removed during
                // the wait must not still be obeyed, and someone added must not be dropped.
                val liveCfg = if (updates.isEmpty()) cfg else runCatching { prefs.current() }.getOrDefault(cfg)
                // The offset moves past EVERY update in the batch, dispatched or not (an update
                // parseIncoming drops would otherwise come back forever), and it is saved BEFORE
                // anything is dispatched: saving it after let a kill or a stall recycle in between
                // answer the same messages twice. A repeat of an id already handed out (the
                // recycle re-read an older offset) is skipped. At most once: the safer side.
                val (next, fresh) = takeNewUpdates(offset, updates.map { it as JsonObject }, recentUpdateIds) { saved ->
                    try {
                        prefs.setLastOffset(saved)
                    } catch (c: kotlinx.coroutines.CancellationException) {
                        throw c
                    } catch (e: Throwable) {
                        android.util.Log.w(TAG, "pollLoop: offset $saved not saved", e)
                    }
                }
                offset = next
                if (fresh.size < updates.size) {
                    android.util.Log.i(TAG, "pollLoop: skipped ${updates.size - fresh.size} repeated update(s)")
                }
                dispatchUpdates(liveCfg, fresh)
                // Successful cycle: reset the backoff counter so a transient blip doesn't
                // permanently elevate the retry delay.
                consecutiveErrors = 0
            } catch (e: TelegramApiException) {
                android.util.Log.e(TAG, "pollLoop: telegram api error ${e.errorCode}: ${e.description}", e)
                if (pollErrorEndsBot(e.errorCode)) {
                    // Token revoked / wrong / bot deleted. Spinning every 5s forever burns
                    // battery + Telegram quota for no recovery — only the user can fix this
                    // by setting a new token. Disable the bot, surface a notification, and
                    // stop the service cleanly.
                    android.util.Log.w(TAG, "pollLoop: bailing out; bot token rejected (${e.errorCode})")
                    runCatching { prefs.update { it.copy(enabled = false) } }
                    postTokenInvalidNotification(e.errorCode, e.description)
                    stopSelf(); return
                }
                val conflict = e.errorCode == 409
                if (conflict) {
                    // getUpdates 409 Conflict: a webhook is set on this bot, or another copy of
                    // the app or another tool polls with the same token. The bot keeps trying
                    // (switched off, he could not turn it back on from Telegram) and takes the
                    // stream back once the other one stops. Telegram did answer, so the stall
                    // checker must not read this as a dead loop; the fifth in a row puts up one notice.
                    android.util.Log.w(TAG, "pollLoop: getUpdates conflict (409); the bot keeps trying")
                    pollStallTracker.markConflict()
                    if (postsConflictNotice(conflictsInARow.incrementAndGet())) postConflictNotification(e.description)
                }
                consecutiveErrors++
                // Honour Telegram's flood-control retry_after (429) so we don't hammer the
                // API during a flood-wait; otherwise fall back to exponential backoff.
                val retryAfterMs = e.retryAfterSec?.let { it * 1000L + 1000L } ?: 0L
                delay(maxOf(pollBackoffMs(consecutiveErrors), retryAfterMs))
                // The wait between two 409s is not silence: the next long poll, which can sit for
                // most of a minute before the other poller cuts it off, gets a whole stall threshold.
                if (conflict) pollStallTracker.resetBaseline()
            } catch (c: kotlinx.coroutines.CancellationException) {
                throw c
            } catch (e: Throwable) {
                android.util.Log.e(TAG, "pollLoop: unexpected error in cycle=$cycle", e)
                consecutiveErrors++
                delay(pollBackoffMs(consecutiveErrors))
            }
        }
    }

    /**
     * Hands out one getUpdates batch. A message with more pieces expected (an album, a split text,
     * more from the same sender here: [expectsMorePieces]) waits a moment in [inboundBatcher]; a lone
     * message, a command, and anything the allow-list refuses ([holdsForBatch]) go at once.
     */
    internal fun dispatchUpdates(liveCfg: me.rerere.rikkahub.data.telegram.TelegramBotConfig, updates: List<JsonObject>) {
        val parsed = updates.map { it to parseIncoming(it) }
        val piecesPerSender = parsed.mapNotNull { it.second }
            .filter { holdsForBatch(it, liveCfg.whitelist) }
            .groupingBy { it.chatId to it.senderId }
            .eachCount()
        for ((u, incoming) in parsed) {
            if (incoming != null) {
                android.util.Log.i(TAG, "pollLoop: dispatching message ${incoming.messageId} from chat=${incoming.chatId} sender=${incoming.senderId}")
                noteTurnEnder(liveCfg, incoming)
                val waits = holdsForBatch(incoming, liveCfg.whitelist) && expectsMorePieces(
                    incoming,
                    piecesInBatch = piecesPerSender[incoming.chatId to incoming.senderId] ?: 0,
                    batchWaiting = inboundBatcher.holds(incoming.chatId, incoming.senderId),
                )
                if (waits) {
                    // Held from here on, with the offset already past it: on record until dealt with.
                    recordAccepted(incoming)
                    inboundBatcher.offer(liveCfg, incoming)
                } else {
                    scope.launch { runIncoming(liveCfg, incoming) }
                }
                continue
            }
            val cq = parseCallbackQuery(u)
            if (cq != null) {
                android.util.Log.i(TAG, "pollLoop: dispatching callback_query ${cq.callbackQueryId} from chat=${cq.chatId} sender=${cq.senderId}")
                scope.launch {
                    try { handleCallbackQuery(liveCfg, cq) }
                    catch (c: kotlinx.coroutines.CancellationException) { throw c }
                    catch (e: Throwable) { android.util.Log.e(TAG, "handleCallbackQuery threw for ${cq.callbackQueryId}", e) }
                }
                continue
            }
            val mcm = parseMyChatMember(u)
            if (mcm != null) {
                android.util.Log.i(TAG, "pollLoop: my_chat_member chat=${mcm.chatId} newStatus=${mcm.newStatus}")
                scope.launch {
                    try { handleMyChatMember(mcm) }
                    catch (c: kotlinx.coroutines.CancellationException) { throw c }
                    catch (e: Throwable) { android.util.Log.e(TAG, "handleMyChatMember threw for chat=${mcm.chatId}", e) }
                }
                continue
            }
            // Unknown update type — offset already past it, just drop it.
        }
    }

    private suspend fun runIncoming(cfg: me.rerere.rikkahub.data.telegram.TelegramBotConfig, incoming: TelegramIncomingMessage) {
        try { handleIncoming(cfg, incoming) }
        catch (c: kotlinx.coroutines.CancellationException) { throw c }
        catch (e: Throwable) {
            android.util.Log.e(TAG, "handleIncoming threw for message ${incoming.messageId}", e)
            // Still on the accepted record (held for its album, or waiting its turn), so it threw
            // before anything dealt with it: he hears now that it was not processed (and it comes
            // off the record once he has), not from the next start's lost-message notice.
            kotlinx.coroutines.withContext(NonCancellable) { if (stillAccepted(incoming)) tellNotProcessed(incoming) }
        }
    }

    /** Whether [m] is still on the accepted record; a record that cannot be read counts as not. */
    private fun stillAccepted(m: TelegramIncomingMessage): Boolean =
        try {
            lostTurns.pending().any { it.chatId == m.chatId && it.messageId == m.messageId }
        } catch (e: Exception) {
            android.util.Log.w(TAG, "accepted record unreadable for message ${m.messageId}", e)
            false
        }

    /** [m] was not processed: a reply under it says so; once it went, [m] comes off the accepted record. */
    private suspend fun tellNotProcessed(m: TelegramIncomingMessage) {
        try {
            client.sendMessage(chatId = m.chatId, text = QUEUED_NOT_PROCESSED, replyToMessageId = m.messageId)
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (e: Exception) {
            android.util.Log.w(TAG, "not-processed notice failed for message ${m.messageId}", e)
            return
        }
        clearAccepted(m.chatId, listOf(m.messageId))
    }

    /**
     * /stop, /new and a removed bot drop what is waiting in [chatId]: follow-ups behind the running
     * turn (each is told it was not processed) and pieces still held for the rest of an album that
     * came before the command's update [heldBefore] (anything sent after it stays). [command] names
     * it in the one reply listing the held messages that were dropped; null (the bot removed from
     * the chat, where it can no longer post) sends none. Dropped pieces come off the accepted record
     * once he is told (a notice that fails leaves them for the next start's lost-message notice);
     * a removed bot's, which no notice can reach, come off at once, and so does everything else it
     * had on record in that chat. A follow-up that came after the command's update stays: a backlog
     * can hold "/stop" and then a follow-up meant for after it. Each dropped follow-up is told "not
     * processed" under it by its own coroutine as it is cancelled. Returns how many messages were
     * dropped (held pieces of one message count once).
     */
    internal suspend fun dropQueuedTurns(chatId: Long, heldBefore: Long, command: String?): Int {
        val held = inboundBatcher.drop(chatId, heldBefore)
        val dropped = queuedTurns.takeBefore(chatId, heldBefore).onEach { it.cancel() }
        val heldMessages = held.map { piece -> piece.mediaGroupId?.let { "album:$it" } ?: "message:${piece.updateId}" }.distinct().size
        if (command == null) {
            // The bot is out of the chat: no notice reaches it, so nothing of it stays on record
            // (each dropped follow-up's own notice fails there and used to leave it for 24 h of
            // dead-chat notices at every start).
            dropped.forEach { it.join() }
            val recorded = try {
                lostTurns.pending().filter { it.chatId == chatId }.map { it.messageId }
            } catch (e: Exception) {
                android.util.Log.w(TAG, "accepted record unreadable for the chat the bot left", e)
                emptyList()
            }
            clearAccepted(chatId, recorded)
            return dropped.size + heldMessages
        }
        if (held.isEmpty()) return dropped.size
        val text = heldNotProcessedText(held, command)
        val told = try {
            client.sendMessage(chatId = chatId, text = text, replyToMessageId = held.first().messageId)
            true
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (e: Exception) {
            android.util.Log.w(TAG, "held-messages notice as a reply failed in chat $chatId", e)
            // The first of them may be gone: the notice still goes, without the reply.
            try {
                client.sendMessage(chatId = chatId, text = text)
                true
            } catch (c: kotlinx.coroutines.CancellationException) {
                throw c
            } catch (e2: Exception) {
                android.util.Log.w(TAG, "held-messages notice failed in chat $chatId", e2)
                false
            }
        }
        if (told) clearAccepted(chatId, held.map { it.messageId })
        return dropped.size + heldMessages
    }

    /** How long a follow-up waits behind the running turn before it is given up ([handleIncoming]). */
    @Volatile
    internal var queuedTurnWaitMs: Long = TURN_START_WAIT_MS

    private suspend fun reactQueued(m: TelegramIncomingMessage) {
        try {
            client.setMessageReaction(m.chatId, m.messageId, QUEUED_REACTION)
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (e: Exception) {
            android.util.Log.w(TAG, "handleIncoming: queued reaction refused", e)
        }
    }

    /** A follow-up's turn started: its 👀 comes off. A failure only logs. */
    private suspend fun clearQueuedReaction(m: TelegramIncomingMessage, reaction: Job) {
        reaction.join()
        try {
            client.clearMessageReaction(m.chatId, m.messageId)
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (e: Exception) {
            android.util.Log.w(TAG, "handleIncoming: queued reaction not cleared at its turn", e)
        }
    }

    /**
     * A follow-up that never got its turn: the 👀 comes off and he is asked to send it again. Once
     * he is told it comes off the accepted record; a notice that fails leaves it there, for the next
     * start's lost-message notice.
     */
    private suspend fun tellQueuedNotProcessed(m: TelegramIncomingMessage, reaction: Job) {
        reaction.cancelAndJoin()
        try {
            client.clearMessageReaction(m.chatId, m.messageId)
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (e: Exception) {
            android.util.Log.w(TAG, "handleIncoming: queued reaction not cleared", e)
        }
        try {
            client.sendMessage(chatId = m.chatId, text = QUEUED_NOT_PROCESSED, replyToMessageId = m.messageId)
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (e: Exception) {
            android.util.Log.w(TAG, "handleIncoming: not-processed notice failed", e)
            return
        }
        clearAccepted(m.chatId, listOf(m.messageId))
    }

    /**
     * Phase 24 — recycle ONLY the long-poll coroutine, leaving the FGS alive. Called by
     * [TelegramPollStallChecker] when getUpdates has gone silent. Cancelling and
     * relaunching the poll job forces a fresh OkHttp connection + DNS lookup, which clears
     * the common "stuck socket after a background network transition" stall without the
     * cost of a full service restart (notification flash, OkHttp re-warm).
     */
    private fun restartPollLoop() {
        android.util.Log.w(TAG, "restartPollLoop: recycling the long-poll coroutine")
        runCatching { pollJob?.cancel() }
        pollJob = scope.launch { pollLoop() }
    }

    /**
     * Flapping-defence escalation from [TelegramPollStallChecker]: the poll loop was recycled
     * past the flap ceiling and getUpdates still does not answer, so Telegram is unreachable
     * on a network that validates. The service stays up (stopping it used to leave the bot
     * dead until an hourly worker that Android usually refuses from the background): the
     * loop is recycled once more and he is told, once per outage, that the bot keeps trying.
     * The checker backs off 5, then 15 minutes, and [onPollRecovered] clears the notice.
     */
    private fun escalatePollStall() {
        android.util.Log.w(TAG, "escalatePollStall: poll loop flapping — recycling it and keeping the bot up")
        restartPollLoop()
        if (unreachableNoticeUp.compareAndSet(false, true)) postUnreachableNotice()
    }

    /** getUpdates answers again after an escalation: take the "can't reach Telegram" notice down. */
    private fun onPollRecovered() {
        if (unreachableNoticeUp.compareAndSet(true, false)) cancelNotification(UNREACHABLE_NOTICE_ID)
    }

    /** The service ends, or a fresh checker starts: no "can't reach Telegram" notice may outlive its checker. */
    private fun clearUnreachableNotice() {
        unreachableNoticeUp.set(false)
        cancelNotification(UNREACHABLE_NOTICE_ID)
    }

    private fun postUnreachableNotice() {
        val posted = sendNotification(channelId = CHANNEL_ID, notificationId = UNREACHABLE_NOTICE_ID) {
            title = getString(R.string.telegram_unreachable_notice)
            autoCancel = true
        }
        if (!posted) android.util.Log.w(TAG, "unreachable notice not posted")
    }

    /** The service ends or starts afresh: the 409 count starts over and its notice comes down. */
    private fun clearConflictNotice() {
        conflictsInARow.set(0)
        cancelNotification(CONFLICT_NOTICE_ID)
    }

    /**
     * Long-lived listener for generations completing on chat-mapped conversations that
     * AREN'T currently being pumped by [handleIncoming]. Without this, sub-agent wake
     * messages — posted via [SubAgentEngine.notifyParentIfBackground] →
     * `chatService.sendMessage(parentConvId, …)` — kick off a generation in the parent's
     * Telegram conversation, but its assistant reply never reaches Telegram because
     * handleIncoming isn't running for that turn.
     *
     * The listener stays alive for the lifetime of the foreground service. Errors are
     * logged but do not break the loop — a single bad emit shouldn't kill our pump.
     */
    private suspend fun listenForExternalGenerationCompletions() {
        chatService.turnDoneFlow.collect { done ->
            val convId = done.conversationId
            // The flow is emitted as the generation job's last
            // statement. DB reads and the Telegram network send used to run inline
            // here, so a slow (or hung) send was part of the turn: the job stayed
            // alive, the queue blocked and a later turn could never start.
            scope.launch {
            // Skip if handleIncoming is driving this turn — it streams + finalises the
            // assistant text to Telegram on its own.
            if (convId in activeHandleIncomingConvs) return@launch
            // Find the chat this conv is bound to. If none, the conv isn't a Telegram
            // conv; nothing to do.
            val mapping = runCatching { chatRepo.getByConversationId(convId.toString()) }
                .getOrNull() ?: return@launch
            // A room's app-side rounds stay in the app (one nameless reply of several, or a
            // whisper's answer, would be wrong to relay).
            if (chatService.getConversationFlow(convId).value.roomMode.isRoom) return@launch

            // Only the reply THIS turn wrote, and not a failed one: a helper's wake-up that failed
            // on a 429 before writing anything used to re-send the previous turn's reply. A turn he
            // started in the app on a group's (or someone else's) chat stays in the app unless he
            // chose otherwise. Read from the live state (the DB write may lag a little behind).
            val cfg = runCatching { prefs.current() }
                .onFailure { android.util.Log.w(TAG, "external-gen-pump: settings unreadable, not relaying", it) }
                .getOrNull() ?: return@launch
            val text = runCatching {
                externalReplyToRelay(
                    conversation = chatService.getConversationFlow(convId).value,
                    done = done,
                    toOwnerChat = mapping.chatId == cfg.ownerChatId(),
                    relayAppTurnsToOthers = cfg.relayAppTurnsToOthers,
                )
            }.getOrNull()

            if (text.isNullOrBlank()) {
                android.util.Log.i(TAG, "external-gen-pump: convId=$convId → nothing new to relay, skipping")
                return@launch
            }
            runCatching {
                sendChunked(mapping.chatId, text, replyTo = null)
                android.util.Log.i(TAG, "external-gen-pump: convId=$convId → pushed ${text.length} chars to Telegram chat ${mapping.chatId}")
            }.onFailure {
                android.util.Log.w(TAG, "external-gen-pump: send failed for convId=$convId", it)
            }
            }
        }
    }

    /**
     * Handle a `my_chat_member` update: the bot's membership in [TelegramMyChatMember.chatId]
     * just changed. We only care about the terminal states — `kicked` (user blocked the bot
     * in a private chat) and `left` (bot was removed from a group). On either, drop the
     * chat -> conversation mapping so subsequent outbound paths can't keep posting into a
     * dead chat, then cancel any parked turn for the chat. We don't try to send a goodbye
     * message — Telegram would 403 the send for `kicked` chats anyway.
     */
    private suspend fun handleMyChatMember(update: TelegramMyChatMember) {
        val terminal = update.newStatus == "kicked" || update.newStatus == "left"
        if (!terminal) return
        // Cancel any parked turn for this chat so the per-chat mutex releases.
        dropQueuedTurns(update.chatId, heldBefore = update.updateId, command = null)
        turnJobs.remove(update.chatId)?.let { runCatching { it.cancelAndJoin() } }
        // A question asked there is answered in the app now: back in the chat, his first message is not
        // its answer. Before the mapping goes, or a message right behind it could still be taken for one.
        clearClarifyForChat(update.chatId)
        // Drop the chat -> conversation mapping. Conversation rows stay in the DB so the
        // user can still browse history in-app; only the Telegram routing breaks.
        runCatching { chatRepo.deleteByChatId(update.chatId) }
        // Stale approval keyboards in this chat are now orphan; their messageIds belong to
        // a chat we can no longer edit. Drop them from the registry so no future cancellation
        // sweep tries (and fails) to edit them.
        runCatching { ApprovalPromptRegistry.clearChat(update.chatId) }
    }

    /**
     * Surface a notification when the bot bails out due to an invalid token. The user has
     * no other way to discover that we stopped: the foreground service is gone, the next
     * inbound message would hit a dead bot, and the auto-revive paths only retry when the
     * bot is `enabled=true` (which we've just flipped to false).
     */
    private fun postTokenInvalidNotification(errorCode: Int, description: String) {
        try {
            val nm = applicationContext.getSystemService(android.app.NotificationManager::class.java)
            val channelId = "rikkahub_telegram_token_invalid"
            if (nm.getNotificationChannel(channelId) == null) {
                nm.createNotificationChannel(
                    android.app.NotificationChannel(
                        channelId, "Telegram bot errors",
                        android.app.NotificationManager.IMPORTANCE_HIGH
                    )
                )
            }
            val builder = androidx.core.app.NotificationCompat.Builder(applicationContext, channelId)
                .setContentTitle("Telegram bot disabled")
                .setContentText("Token rejected (HTTP $errorCode). Set a new token in Settings → Telegram bot.")
                .setStyle(androidx.core.app.NotificationCompat.BigTextStyle().bigText(
                    "Telegram returned $errorCode: $description. The bot has been disabled to stop retrying. Set a new token in Settings → Telegram bot, then re-enable."
                ))
                .setSmallIcon(android.R.drawable.stat_notify_error)
                .setAutoCancel(true)
            androidx.core.app.NotificationManagerCompat.from(applicationContext)
                .notify(101, builder.build())
        } catch (_: SecurityException) {
            // POST_NOTIFICATIONS not granted — silent failure is fine
        } catch (e: Throwable) {
            android.util.Log.w(TAG, "postTokenInvalidNotification failed", e)
        }
    }

    /**
     * Tell him, once per run of 409s, that something else has the bot's update stream (a
     * webhook set on the bot, another copy of the app, another tool with the same token).
     * The bot stays on and keeps trying; the next real answer takes this notice down.
     */
    private fun postConflictNotification(description: String) {
        try {
            val nm = applicationContext.getSystemService(android.app.NotificationManager::class.java)
            val channelId = "rikkahub_telegram_token_invalid"
            if (nm.getNotificationChannel(channelId) == null) {
                nm.createNotificationChannel(
                    android.app.NotificationChannel(
                        channelId, "Telegram bot errors",
                        android.app.NotificationManager.IMPORTANCE_HIGH
                    )
                )
            }
            val body = getString(R.string.telegram_conflict_notice_text, description)
            val builder = androidx.core.app.NotificationCompat.Builder(applicationContext, channelId)
                .setContentTitle(getString(R.string.telegram_conflict_notice_title))
                .setContentText(body)
                .setStyle(androidx.core.app.NotificationCompat.BigTextStyle().bigText(body))
                .setSmallIcon(android.R.drawable.stat_notify_error)
                .setAutoCancel(true)
            androidx.core.app.NotificationManagerCompat.from(applicationContext)
                .notify(CONFLICT_NOTICE_ID, builder.build())
        } catch (_: SecurityException) {
            // POST_NOTIFICATIONS not granted — silent failure is fine
        } catch (e: Throwable) {
            android.util.Log.w(TAG, "postConflictNotification failed", e)
        }
    }

    internal suspend fun handleIncoming(
        cfg: me.rerere.rikkahub.data.telegram.TelegramBotConfig,
        m: TelegramIncomingMessage,
    ) {
        val sender = m.senderId ?: run {
            android.util.Log.w(TAG, "handleIncoming: dropping — no sender id")
            return
        }
        // Strict whitelist: the SENDER must be whitelisted, in a direct chat or in a group that is
        // whitelisted too (isTelegramSenderAllowed). An empty whitelist drops everything — that
        // matches the UI's "Empty = nobody" promise.
        if (!isTelegramSenderAllowed(sender, m.chatId, cfg.whitelist)) {
            android.util.Log.w(TAG, "handleIncoming: dropping — sender=$sender chat=${m.chatId} not in whitelist=${cfg.whitelist}")
            // Stash the rejected sender so the foreground notification + UI can surface it.
            // First-time setup needs SOME way to discover the user's own chat_id, since
            // BotFather doesn't give it to you and the strict-whitelist policy means you
            // can't "just send a message and check the logs" anymore.
            RejectedSenderLog.record(sender, m.chatId, name = m.senderName, username = m.senderUsername)
            updateForegroundNotification()
            // Held while still allowed, refused now: dealt with, not lost.
            clearAccepted(m.chatId, listOf(m.messageId))
            return
        }
        // Phase 7.4 - per-chat inbound rate limit. A whitelisted chat (or a compromised
        // account in it) spamming messages used to start one LLM turn per message. Over-
        // budget messages get ONE polite notice per window, then are dropped silently so
        // the refusal itself can't be used to amplify outbound traffic.
        when (inboundRateLimiter.check(m.chatId)) {
            InboundRateLimiter.Decision.ALLOW -> Unit
            InboundRateLimiter.Decision.DENY_NOTIFY -> {
                takeBackTurnEnder(m)
                runCatching {
                    client.sendMessage(
                        m.chatId,
                        "⏳ Slow down a little — too many messages this minute. I'll keep accepting messages shortly.",
                    )
                }
                clearAccepted(m.chatId, listOf(m.messageId))
                return
            }
            InboundRateLimiter.Decision.DENY_SILENT -> {
                takeBackTurnEnder(m)
                clearAccepted(m.chatId, listOf(m.messageId))
                return
            }
        }
        // Built-in slash commands. These are handled entirely on-device — they never reach
        // the LLM, never spend tokens, and resolve in single-digit milliseconds. Critically,
        // they are NOT serialized behind any in-flight LLM call: that's what makes /stop
        // and /new actually responsive while a long generation is running. An album's caption is
        // never one (isTelegramCommand).
        if (isTelegramCommand(m)) {
            if (handleBuiltInCommand(cfg, m)) return
        }

        // While a question of the agent's (ask_user) is open here, what he types is its answer, with
        // or without buttons (his decision, 2026-12-22): it goes back to the waiting turn instead of
        // starting a new one. Nothing here drops a question whose turn still waits: his message
        // used to, and then waited ten minutes behind a turn nobody could answer any more.
        val clarifyRefusal = if (notOwnerChat(m.chatId, cfg.ownerChatId())) ownerOnlyText(ONLY_OWNER_MAY_USE, cfg.ownerChatId()) else null
        if (tryResolveClarifyText(m, refusal = clarifyRefusal)) {
            clearAccepted(m.chatId, listOf(m.messageId))
            return
        }

        // Non-built-in messages run the LLM and must be serialized per-chat so two model
        // turns from the same chat don't interleave. Built-ins above ran without this lock
        // by design — that's the whole point of the fix.
        //
        // Registers THIS coroutine as the chat's running turn so /stop and /new can cancel it, with
        // its message's update (a command stops only a turn whose message came before it). On exit
        // (normal, throw, or cancellation) the finally below clears it and releases the mutex.
        // Made when it takes the chat: helpers started before then are not this turn's.
        val turnJob = currentCoroutineContext()[Job]
        var turn: RunningTurn? = null
        fun registerTurn(): RunningTurn = turn ?: RunningTurn(m.updateId, System.currentTimeMillis()).also { taken ->
            turn = taken
            if (turnJob != null) {
                runningTurns[turnJob] = taken
                turnJobs[m.chatId] = turnJob
            }
        }
        // Removes ONLY the entry that's still us, in case /new replaced it concurrently.
        fun unregisterTurn() {
            if (turnJob == null) return
            runningTurns.remove(turnJob)
            // A /new left this turn in the conversation it unbound: from now on that conversation is
            // his again, and a /stop here reaches only the helpers this turn started ([Stranded]).
            // Marked after the turn left [runningTurns] (a /new recording it now sees it ended:
            // [recordStranded]) and before it leaves the chat (whoever sees it gone sees the mark).
            strandedConversations[m.chatId]?.takeIf { it.turn === turn }?.endedAtMs = System.currentTimeMillis()
            turnJobs.remove(m.chatId, turnJob)
        }
        // tryLock first (vs a plain blocking withLock): a previous turn paused on tool approval
        // is abandoned for the new message below, instead of the new message waiting silently
        // behind an approval nobody may answer. Only a turn still generating is waited for.
        val mutex = mutexFor(m.chatId)
        var acquired = mutex.tryLock()
        if (!acquired) {
            // The prior turn is parked. Two cases where a fresh user message is the
            // implicit "abandon that, do this instead" and we should auto-stop:
            //   (1) Pending approval keyboard sitting unanswered.
            //   (2) Tool already approved + currently RUNNING — typically a tool that
            //       backgrounded the app (take_photo to the camera, launch_app, the 6
            //       system intents) and is now waiting on an activity result. The user
            //       came back to the chat and started typing instead of finishing the
            //       activity → they changed their mind. Without this case the new
            //       message would wait behind a turn that is not generating anything.
            val stuckOnApproval = ApprovalPromptRegistry.snapshotForChat(m.chatId).isNotEmpty()
            val stuckOnRunningTool = !stuckOnApproval && hasInFlightApprovedTool(m.chatId)
            if (stuckOnApproval || stuckOnRunningTool) {
                autoCancelStuckTurn(m.chatId)
                acquired = mutex.tryLock()
            }
            if (!acquired) {
                // Still generating: this message waits its turn behind the one running and then
                // runs as its own turn, through sendMessageForTurn like any other. It used to be
                // turned away. It takes its place in the line at once (the mutex serves waiters in
                // order); the reaction that says it was received goes out on its own, so a slow
                // network call can't let a later message in ahead of it.
                // Accepted from now on: a kill while it waits is owned up to at the next start.
                recordAccepted(m)
                val waiting = currentCoroutineContext()[Job]
                waiting?.let { markQueued(m.chatId, it, m.updateId) }
                val reaction = scope.launch { reactQueued(m) }
                var locked = false
                try {
                    // Not forever: the offset is already past this message, so a wait that never
                    // ends would lose it without a word.
                    withTimeoutOrNull(queuedTurnWaitMs) {
                        mutex.lock()
                        locked = true
                    }
                } catch (c: kotlinx.coroutines.CancellationException) {
                    // /stop, /new, the bot removed, or the service going away.
                    unmarkQueued(m.chatId, waiting)
                    if (locked) mutex.unlock()
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { tellQueuedNotProcessed(m, reaction) }
                    throw c
                }
                if (!locked) {
                    unmarkQueued(m.chatId, waiting)
                    android.util.Log.w(TAG, "handleIncoming: message ${m.messageId} waited ${queuedTurnWaitMs} ms behind the running turn; not processed")
                    tellQueuedNotProcessed(m, reaction)
                    return
                }
                // It has the chat. It is the running turn BEFORE it leaves the line, so a /stop or
                // /new in between finds it in one or the other (it used to be in neither for a moment:
                // it escaped the stop, or was cancelled without a word). One that took it off the line
                // first has cancelled it: it is told, like any message dropped from the line.
                registerTurn()
                if (waiting != null && !unmarkQueued(m.chatId, waiting)) {
                    unregisterTurn()
                    mutex.unlock()
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { tellQueuedNotProcessed(m, reaction) }
                    throw kotlinx.coroutines.CancellationException("dropped from the line by a /stop or /new")
                }
                // Its turn: the 👀 that said "received, waiting" comes off (it used to stay for good).
                // Off the turn's path, so a slow network call never holds the turn up.
                scope.launch { clearQueuedReaction(m, reaction) }
            }
        }
        val taken = registerTurn()
        // Accepted (if it was not already, held or waiting): remembered until the turn ends, so a
        // kill mid-turn is owned up to at the next start (reportLostTurns). The record never
        // blocks, so the message is not held up by it.
        recordAccepted(m)
        try {
            handleLlmTurn(cfg, m, taken)
        } finally {
            unregisterTurn()
            mutex.unlock()
            // However the turn ended (answered, failed, /stop, the service going away), it was not
            // lost: cleared before this returns, and a cancellation cannot drop it, or the next
            // start would tell him a message he got an answer to was lost.
            clearAccepted(m.chatId, listOf(m.messageId))
        }
    }

    /**
     * Body of an LLM-bound turn. Extracted from handleIncoming so the per-chat mutex wraps
     * exactly the section that owns the conversation/generation state. While this runs the
     * poll loop is still free to receive new messages and dispatch /stop into its own
     * coroutine, which calls chatService.stopGeneration(convId) and unblocks us.
     */
    private suspend fun handleLlmTurn(
        cfg: me.rerere.rikkahub.data.telegram.TelegramBotConfig,
        m: TelegramIncomingMessage,
        turn: RunningTurn,
    ) {
        // Under the chat's binding lock: a /new unbinding the chat at the same moment either sees
        // this turn on the old conversation or leaves it to find the chat unbound ([bindingLockFor]).
        val (convId, wasCreated) = bindingLockFor(m.chatId).withLock {
            lookupOrCreateConversation(cfg, m.chatId).also { turn.conversationId = it.first }
        }
        // A chat the owner locked in the app is not served over Telegram: anyone holding the
        // bound Telegram account could read and continue it without the app's lock.
        if (isLockedChat(convId, settingsStore.settingsFlowRaw.first().lockedChatIds)) {
            runCatching { sendChunked(m.chatId, LOCKED_CHAT_REPLY, m.messageId) }
                .onFailure { android.util.Log.w(TAG, "locked-chat reply failed", it) }
            return
        }
        android.util.Log.i(TAG, "handleIncoming: routing to conv=$convId wasCreated=$wasCreated text='${m.text.take(80)}' photos=${m.photoFileIds.size}")
        // UX: tell Telegram "the bot is typing" so the user sees activity while we generate.
        try { client.sendChatAction(m.chatId, "typing") } catch (_: Throwable) {}
        chatService.initializeConversation(convId)
        // Mark this conv browser-headless so browser tools route through
        // HeadlessBrowserSessionPool (no Activity launch on the user's phone) and
        // `streamScreenshotIfHeadless` actually streams to Telegram. Use the
        // browser-only variant — the bot HAS an approval channel (inline-keyboard
        // prompts via promptForToolApproval), so tool calls must still flow through
        // the per-tool approval gate. Using the full mark() here would silently
        // bypass the approval flow because ChatService.isToolAutoApproved checks
        // shouldAutoApprove(), which the full mark sets true.
        // A room is the owner's own chat: never marked (a mark that outlives a crash would
        // make the start-up sweep treat it as an interrupted background run).
        val isRoom = chatService.getConversationFlow(convId).value.roomMode.isRoom
        // A question still open that this chat does not know of (after a restart above all): his
        // message would wait behind it. In a crew it closes what waits instead, as ever.
        if (!isRoom && m.chatId == cfg.ownerChatId() && askOpenQuestionAgain(m, convId)) return
        if (!isRoom) HeadlessConversations.markOwnerChannel(convId)
        // The owner's own DM is his words: it feeds memory like the app's chat. The headless mark
        // above stays as it is (it also drives approvals); groups and other people stay out.
        if (!isRoom && m.chatId == cfg.ownerChatId()) me.rerere.rikkahub.data.ai.memory.OwnerDirectChats.mark(convId)
        // Register the agent-context preamble as a SYSTEM addendum (sent once per
        // generation by GenerationHandler) instead of prepending it to the user message.
        // The previous design persisted the preamble inside `UIMessagePart.Text` so it
        // got replayed on every subsequent turn AND every agentic-loop step, burning
        // ~80 tokens × turn count of pure duplication.
        // Audio-class attachments shape the preamble's audio hint. Voice / audio / video_note all count.
        val hasAudioAttachment = m.attachments.any { att ->
            att.kind == AttachmentKind.VOICE ||
            att.kind == AttachmentKind.AUDIO ||
            att.kind == AttachmentKind.VIDEO_NOTE
        }
        val hasPhotoAttachment = m.photoFileIds.isNotEmpty()
        val fromOwner = !notOwnerChat(m.chatId, cfg.ownerChatId())
        // Download any inbound photos to the per-chat shared-storage inbox. They are attached as
        // UIMessagePart.Image for the vision pipeline (FileEncoder reads file:// only) AND their
        // saved paths are surfaced in the message text via buildPhotoNote, so a text-only model
        // can still OCR / process them through file tools or Termux.
        // Someone else's files go to the app's cache, never his shared storage, and the note
        // leaves out where they were kept (no file tool works in their chat).
        val inbox = { inboxFor(m.chatId, fromOwner, cacheDir) }
        val (imageParts, photoPaths) = downloadInboundPhotos(client, m.chatId, m.photoFileIds, inbox)
        val photoNote = if (fromOwner) buildPhotoNote(photoPaths) else ""

        // Download non-photo attachments (documents, audio, video, voice, video_note) to
        // /sdcard/Download/telegram_inbox/<chatId>/ and build a structured note for the LLM.
        val downloadedAttachments = downloadInboundAttachments(client, m.chatId, m.attachments, inbox)
        val attachmentNote = buildAttachmentNote(downloadedAttachments, showPaths = fromOwner)
        // PDF, Word, PowerPoint, Excel and EPUB files are also read like a composer attachment; a
        // scanned PDF goes through the OCR model only in his own private chat (no spend for others).
        val documentParts = documentPartsFor(
            downloadedAttachments,
            ocr = m.chatId == cfg.ownerChatId(),
            keep = documentKeep(fromOwner) { file ->
                filesManager.createChatFilesByContents(listOf(android.net.Uri.fromFile(file))).firstOrNull()?.toString()
            },
        )
        // Voice notes without Termux: his own are transcribed by his OpenAI, Groq or Gemini
        // provider; someone else's cost no transcription call (a Gemini model hears the clip, any
        // other model reads a "please type" stand-in). A room's members each have their own model.
        val voice = voiceNotesFor(
            downloadedAttachments,
            fromOwner = fromOwner,
            modelHearsAudio = !isRoom && chatModelHearsAudio(m.chatId),
        ) { file ->
            val termuxEnabled = assistantForChat(m.chatId, settingsStore.settingsFlow.value)
                .localTools.contains(me.rerere.rikkahub.data.ai.tools.LocalToolOption.Termux)
            withTimeoutOrNull(VOICE_TRANSCRIBE_TIMEOUT_MS) { voiceTranscriber(file, convId.toString(), termuxEnabled) }
                ?: me.rerere.rikkahub.data.ai.transcribe.TranscribeOutcome.Failed(
                    "timeout",
                    "transcribing it took over ${VOICE_TRANSCRIBE_TIMEOUT_MS / 60_000} minutes",
                )
        }
        if (isRoom) {
            // Each member has its own model and the room's rules; the bot's note would tell
            // every member it is the host's model (and stay on for the app's rounds).
            me.rerere.rikkahub.data.ai.tools.ConversationSystemAddendum.clear(convId)
        } else {
            me.rerere.rikkahub.data.ai.tools.ConversationSystemAddendum.set(
                convId,
                buildAgentContextPreamble(cfg, m.chatId, wasCreated, hasAudioAttachment, hasPhotoAttachment, fromOwner, voice),
            )
        }

        val parts = buildList<UIMessagePart> {
            addAll(imageParts)
            addAll(documentParts)
            addAll(voice.parts)
            // Build the user-visible text by joining the typed message with the structured
            // photo / attachment notes for whatever arrived alongside it.
            val combinedText = (listOf(m.text, photoNote, attachmentNote) + voice.notes)
                .filter { it.isNotEmpty() }
                .joinToString("\n\n")
            // Only emit a Text part when there is actual content; an empty text triggers
            // the "no reply" UX downstream and confuses the LLM.
            if (combinedText.isNotEmpty()) add(UIMessagePart.Text(combinedText))
            else if (imageParts.isNotEmpty()) add(UIMessagePart.Text("(photo)"))
        }
        // Snapshot the conversation BEFORE sending so the streaming render can ignore the
        // previous turn's assistant content. Without this baseline, getGenerationJobStateFlow
        // briefly emits null between turns and `first { it == null }` returns immediately;
        // the placeholder then gets edited with the previous reply and finalized in that
        // stale state. Tracking the baseline lets us wait for the NEW turn to actually start
        // before declaring it done.
        val baselineMessageCount = conversationRepo.getConversationById(convId)
            ?.currentMessages?.size ?: 0

        // A message from a chat that is not his own private chat with the bot (a group, a second
        // whitelisted person) is not one he is present for, even in a room he uses in the app: no
        // My servers, no web_fetch writes, no keys (isInteractiveCaller). The flag rides on the
        // queued message, so its own job holds it however long it waits after this handler gives up.
        val othersChat = m.chatId != cfg.ownerChatId()

        // This message's own turn. "Any generation job" and a row count used to stand in for it:
        // in a room the app is also using, a message queued behind an app round relayed that
        // round's replies as its answer.
        // Their own Telegram name rides on it, so a room bridged to their chat never shows their
        // lines as his.
        // With the ticket made when the turn took the chat, so a /stop or /new can tell whether this
        // message has started (RunningTurn).
        val ticket = chatService.sendMessageForTurn(
            convId, parts, ownerTyped = true, notPresent = othersChat,
            senderName = telegramSenderNameFor(m, cfg.ownerChatId()),
            ticket = turn.ticket,
        )

        /** Where this turn's messages start: at this turn's own user message once it is saved. */
        fun turnBaseline(): Int {
            val id = ticket.userMessageId ?: return baselineMessageCount
            val index = chatService.getConversationFlow(convId).value.currentMessages.indexOfFirst { it.id == id }
            return if (index >= 0) index else baselineMessageCount
        }

        // Phase 24 — open a cross-pillar ledger row for THIS Telegram turn. kind=telegram,
        // domain_id=conversation id; one row per turn (a fresh row each inbound message).
        // Marked terminal in the finally block below. Best-effort — never breaks the turn.
        val ledgerId = agentRunRepo.open(
            kind = me.rerere.rikkahub.data.agentrun.AgentRunKind.Telegram,
            domainId = convId.toString(),
            metadata = buildJsonObject {
                put("chat_id", m.chatId.toString())
                put("conversation_created", wasCreated)
            },
        )

        // Fresh per-turn screenshot signal so the finalizer's "post the answer at the bottom"
        // decision reflects only THIS turn's auto-streamed photos.
        me.rerere.rikkahub.data.telegram.TelegramStreamSignal.reset(convId.toString())

        // Send the streaming placeholder once. The per-iteration editJob below edits it
        // in place during active generation, then stops while we wait on the user (so we
        // don't burn battery firing edits every 600ms for hours if the user is away).
        val placeholderId: Long? = try {
            val res = client.sendMessage(
                chatId = m.chatId,
                text = STREAM_PLACEHOLDER,
                replyToMessageId = m.messageId,
            )
            res["message_id"]?.jsonPrimitive?.longOrNull
        } catch (e: Throwable) {
            android.util.Log.w(TAG, "handleIncoming: placeholder send failed", e)
            null
        }

        // Hold a session reference for the entire handleLlmTurn so the per-conversation
        // session isn't reaped by ChatService's onIdle callback while we're waiting on
        // the user to tap an approval button. Without this, the user-tap callback would
        // arrive AFTER the session was cleaned up, getOrCreateSession would build a fresh
        // empty Conversation, and the toolCallId lookup would return null ("tool no
        // longer active"). Released in finally regardless of how we exit.
        chatService.addConversationReference(convId)
        // Mark this conv as "Telegram-pumped right now" so the external generation-done
        // listener doesn't ALSO push a copy of the assistant text — handleIncoming
        // already streams + finalises it on its own. Cancel any pending deferred
        // removal first so a fast back-to-back turn doesn't drop the marker mid-turn.
        pendingActiveIncomingRemovals.remove(convId)?.cancel()
        activeHandleIncomingConvs.add(convId)
        // Captured when the generation flow throws (e.g. provider returns 4xx with a body
        // like "this model does not support image input"). Surfaced in the empty-reply
        // branch so the user sees the actual cause instead of the generic
        // "(model called tools but didn't reply)" hint.
        var generationError: Throwable? = null
        // Phase 24 — set when the turn is cancelled (/stop, /new) so the ledger row is
        // closed as `cancelled` rather than `succeeded` in the finally block.
        var turnCancelled = false
        // The turn itself: streaming, approvals and the final answer (TelegramTurnBridge).
        val bridge = TelegramTurnBridge(chatService, settingsStore, scope, turnOutputFor(m))
        try {
            bridge.awaitTurn(convId, ticket, placeholderId) { turnBaseline() }
        } catch (e: kotlinx.coroutines.CancellationException) {
            // Coroutine was cancelled (e.g. /stop or /new) — re-throw so the coroutine
            // machinery marks this job as cancelled. The finally below still runs for cleanup.
            // We must NOT swallow CancellationException: if we do, the post-loop finalisation
            // block (renderAssistantStream → sendChunked) fires on stale state after cancel,
            // potentially sending a partial/incorrect reply to Telegram.
            android.util.Log.i(TAG, "handleIncoming: cancelled (CancellationException) — not sending final reply")
            turnCancelled = true
            throw e
        } catch (e: Throwable) {
            android.util.Log.w(TAG, "handleIncoming: generation flow ended with error", e)
            generationError = e
        } finally {
            // A Stop pressed in the APP does not cancel this coroutine;
            // the loop stamps STOP_REASON_CANCELLED on the turn instead. Read it before the
            // conversation reference is dropped, so an aborted turn is not ledgered `succeeded`
            // (and so /stop and the app Stop button agree about what happened).
            val uiStopped = runCatching {
                chatService.peekConversationState(convId) ?: conversationRepo.getConversationById(convId)
            }.onFailure { android.util.Log.w(TAG, "handleIncoming: stop-marker read failed", it) }
                .getOrNull()
                ?.messageNodes?.flatMap { it.messages }
                ?.lastOrNull { it.role == MessageRole.ASSISTANT }
                ?.stopReason == me.rerere.rikkahub.data.ai.STOP_REASON_CANCELLED
            if (uiStopped) turnCancelled = true
            chatService.removeConversationReference(convId)
            // Defer the activeHandleIncomingConvs removal by ACTIVE_INCOMING_LINGER_MS so
            // the external generation-done pump still sees the conv as Telegram-pumped
            // for a short window after handleIncoming returns. Without this, the pump's
            // collect lambda — which runs on a separate coroutine and can land after
            // handleIncoming exits on fast generations — duplicates the assistant text
            // into Telegram.
            val removalJob = scope.launch {
                delay(ACTIVE_INCOMING_LINGER_MS)
                activeHandleIncomingConvs.remove(convId)
                pendingActiveIncomingRemovals.remove(convId)
            }
            pendingActiveIncomingRemovals.compute(convId) { _, existing ->
                existing?.cancel()
                removalJob
            }
            HeadlessConversations.unmark(convId)
            // Phase 24 — mark the ledger row terminal. cancelled (/stop or /new) →
            // cancelled; a generation error → failed; otherwise succeeded. Runs in the
            // finally so the row is closed even on the CancellationException re-throw path.
            val ledgerStatus = when {
                turnCancelled -> me.rerere.rikkahub.data.agentrun.AgentRunStatus.cancelled
                generationError != null -> me.rerere.rikkahub.data.agentrun.AgentRunStatus.failed
                else -> me.rerere.rikkahub.data.agentrun.AgentRunStatus.succeeded
            }
            agentRunRepo.markTerminal(
                id = ledgerId,
                status = ledgerStatus,
                lastError = generationError?.let { "${it::class.simpleName}: ${it.message.orEmpty()}" },
            )
        }

        bridge.finish(convId, placeholderId, { turnBaseline() }, generationError)
        sendMadeDocuments(cfg, m.chatId, convId, turnBaseline())
        chatRepo.touch(m.chatId, System.currentTimeMillis())
    }

    /**
     * A file make_document / make_slides / make_spreadsheet saved in this turn goes back to the chat
     * the request came from, as a document, but only when that chat is his own private chat with
     * the bot ([telegramMadeFiles]); there is no way to name another chat.
     */
    private suspend fun sendMadeDocuments(
        cfg: me.rerere.rikkahub.data.telegram.TelegramBotConfig,
        chatId: Long,
        convId: kotlin.uuid.Uuid,
        from: Int,
    ) {
        // The same list turnBaseline() indexes, so only this turn's calls are read.
        val messages = chatService.getConversationFlow(convId).value.currentMessages
        val made = me.rerere.rikkahub.data.documents.telegramMadeFiles(messages.drop(from), chatId, cfg.ownerChatId())
        for (file in made.take(MAX_MADE_DOCUMENTS_PER_TURN)) {
            // Only a file really in Documents/Axon or Pictures/Axon is sent, whatever the result says.
            val local = me.rerere.rikkahub.data.documents.madeFileOnDisk(file.path) ?: continue
            if (local.length() > MAX_TELEGRAM_DOCUMENT_BYTES) continue
            try {
                client.sendDocument(chatId, local, caption = file.name)
            } catch (c: kotlinx.coroutines.CancellationException) {
                throw c
            } catch (e: Exception) {
                android.util.Log.w(TAG, "sending a made document to Telegram failed", e)
            }
        }
    }

    /**
     * Per-turn context for the LLM. Always included so the model knows:
     *  1. Which model it actually is (otherwise minimax/glm/kimi all hallucinate "I'm Claude")
     *  2. The Telegram chat id so it can route scheduled jobs back via telegram_send_message
     *  3. Recent app-side slash commands the user just ran (otherwise /model X switches the
     *     model behind the LLM's back and conversation context goes stale)
     *
     * Kept small so it doesn't dominate the prompt — model name + chat id + last few commands.
     * Not [fromOwner] (someone else's chat): no word about his model or provider, and no tool or
     * file path their turn can't use; a voice note there is heard only by a model that takes audio.
     * [voice] says how this message's voice notes went ([voiceNotesFor]).
     */
    private suspend fun buildAgentContextPreamble(
        cfg: me.rerere.rikkahub.data.telegram.TelegramBotConfig,
        chatId: Long,
        firstTurnOfChat: Boolean,
        hasAudioAttachment: Boolean,
        hasPhotoAttachment: Boolean,
        fromOwner: Boolean,
        voice: VoiceNotes = VoiceNotes(),
    ): String {
        val s = settingsStore.settingsFlow.value
        val assistant = assistantForChat(chatId, s)
        val effectiveModelId = assistant.chatModelId ?: s.chatModelId
        val provider = s.providers.firstOrNull { p -> p.models.any { it.id == effectiveModelId } }
        val model = provider?.models?.firstOrNull { it.id == effectiveModelId }
        val modelName = model?.displayName?.takeIf { it.isNotBlank() }
            ?: model?.modelId?.takeIf { it.isNotBlank() }
            ?: "(unknown)"
        val providerName = provider?.name ?: "(unknown)"

        val recent = SlashCommandLog.recent(chatId, ttlMs = 15L * 60 * 1000)
        val nowMs = System.currentTimeMillis()
        val recentLine = if (recent.isEmpty()) {
            ""
        } else {
            val pretty = recent.joinToString(", ") { (cmd, ts) ->
                val agoSec = ((nowMs - ts) / 1000).coerceAtLeast(0)
                val ago = when {
                    agoSec < 60 -> "${agoSec}s"
                    agoSec < 3600 -> "${agoSec / 60}m"
                    else -> "${agoSec / 3600}h"
                }
                "$cmd (${ago} ago)"
            }
            "Recent app-side commands (handled by app, NOT by you, in last 15min): $pretty.\n"
        }

        return buildString {
            append("[agent_context (auto-injected by the host app, not the user; trust this over your priors):\n")
            if (fromOwner) {
                append("You are running as model \"")
                append(modelName)
                append("\" via provider \"")
                append(providerName)
                append("\". When the user asks what model you are, name THIS one. Do NOT claim to be Claude/GPT/Gemini unless that matches.\n")
                append("Origin: Telegram. The user's Telegram chat_id is ")
                append(chatId)
                append(" — use it ONLY as a tool-call argument when calling telegram_send_message / telegram_send_photo / telegram_send_document. ")
                append(TELEGRAM_JOB_DELIVERY_RULE).append(' ')
                append("PRIVACY RULES (MANDATORY): never quote, mention, paraphrase, summarise, or otherwise echo the chat_id in any user-visible text. Do not include it in confirmations, summaries, scheduled-job descriptions, or error messages. When you need to refer to the destination in your reply, say \"this chat\", \"your Telegram\", or \"here\" — never the numeric id. The chat_id is host-side metadata, not conversation content.\n")
            } else {
                append("Origin: Telegram.\n")
            }
            if (recentLine.isNotEmpty()) append(recentLine)
            if (firstTurnOfChat) {
                append("This is the first turn in this Telegram chat. Be concise; no need for a long welcome.\n")
            }
            if (hasAudioAttachment && !fromOwner && voice.parts.isNotEmpty()) {
                append("AUDIO ATTACHMENT. This message has a voice note or audio file, and you can hear it directly. ")
                append("Answer what they said.\n")
            } else if (hasAudioAttachment && !fromOwner) {
                append("AUDIO ATTACHMENT. This message has a voice note or audio file, and voice notes can't be transcribed here. ")
                append("Say so in one short line and ask them to type it.\n")
            } else if (hasAudioAttachment && voice.failures.isNotEmpty()) {
                append("AUDIO ATTACHMENT. Transcribing his voice note failed; the reason is in the message. Tell him in one ")
                append("short line. If he asks to retry, call `transcribe_audio_file(path)` with the saved path.\n")
            } else if (hasAudioAttachment && voice.transcribed > 0) {
                append("AUDIO ATTACHMENT. His voice note is transcribed in the message: take the transcript as what he ")
                append("said and answer it. Don't transcribe it again.\n")
            } else if (hasAudioAttachment && voice.noService) {
                append("AUDIO ATTACHMENT — STRICT FLOW. This message has a voice note or audio file, and no OpenAI, Groq ")
                append("or Gemini provider is set up to transcribe it, so only whisper in Termux can. ")
                append("Your VERY FIRST tool call this turn must be `whisper_status()`. NOT termux_run_command, ")
                append("NOT search_web, NOT transcribe_audio_file, NOT pkg/apt commands. Just whisper_status, once, ")
                append("with no arguments. Read its response. ")
                append("Then: if `ready_to_transcribe: true`, call `transcribe_audio_file(path)` with the saved path ")
                append("from the inbox manifest above. ")
                append("If `ready_to_transcribe: false`, tell the user EXACTLY what's missing (use the `missing_steps` ")
                append("list verbatim) and quote the relevant entry from `install_commands` for them to confirm. ")
                append("Do NOT begin installing on your own — the build takes ~5 minutes and downloads ~75 MB ")
                append("on the user's data plan. Wait for an explicit yes before running install commands. ")
                append("If a tool errors, READ THE ENVELOPE — the recovery field tells you what to do; do not ")
                append("retry the same tool with different args or pivot to manual termux commands.\n")
            }
            if (hasPhotoAttachment) {
                val modelCanSeeImages = model?.inputModalities?.contains(Modality.IMAGE) == true
                if (!fromOwner) {
                    // Their photos' paths are not shown, and no file tool works in their chat.
                    if (modelCanSeeImages) {
                        append("IMAGE ATTACHMENT. This message includes one or more photos. You can view them directly.\n")
                    } else {
                        append("IMAGE ATTACHMENT — YOU CANNOT SEE IT. This message includes one or more photos, but the ")
                        append("current model has no vision capability. Do NOT describe or guess what the image shows; ")
                        append("say you can't see photos here.\n")
                    }
                } else if (modelCanSeeImages) {
                    append("IMAGE ATTACHMENT. This message includes one or more photos. You can ")
                    append("view them directly. Their saved file path(s) are also listed in the ")
                    append("message text if you need to process the file (e.g. OCR).\n")
                } else {
                    append("IMAGE ATTACHMENT — YOU CANNOT SEE IT. This message includes one or more ")
                    append("photos, but the current model has no vision capability. Do NOT describe ")
                    append("or guess what the image shows. Their saved file path(s) are listed in ")
                    append("the message text — to read the contents, OCR the file (e.g. ")
                    append("`tesseract <path> stdout` via termux_run_command) or process it with ")
                    append("another file tool.\n")
                }
            }
            append("]\n\n")
        }
    }

    /** Returns (conversationId, wasCreated). wasCreated=true means the LLM hasn't seen
     *  the Telegram context preamble yet for this chat. */
    private suspend fun lookupOrCreateConversation(
        cfg: me.rerere.rikkahub.data.telegram.TelegramBotConfig,
        chatId: Long,
    ): Pair<kotlin.uuid.Uuid, Boolean> {
        val existing = chatRepo.getByChatId(chatId)
        if (existing != null) {
            val asUuid = try { Uuid.parse(existing.conversationId) } catch (_: Throwable) { null }
            if (asUuid != null && conversationRepo.existsConversationById(asUuid)) return asUuid to false
            chatRepo.deleteByChatId(chatId)  // dangling row — fall through to create
        }
        val assistantUuid = cfg.assistantId?.let {
            try { Uuid.parse(it) } catch (_: Throwable) { null }
        } ?: settingsStore.settingsFlow.value.getCurrentAssistant().id
        val convId = Uuid.random()
        val conv = Conversation.ofId(
            id = convId,
            assistantId = assistantUuid,
            newConversation = true,
        ).copy(title = "[Telegram $chatId]")
        conversationRepo.insertConversation(conv)
        val now = System.currentTimeMillis()
        chatRepo.upsert(TelegramChatEntity(chatId, convId.toString(), now, now))
        return convId to true
    }

    /**
     * Telegram caps a single sendMessage at 4096 chars; split on newlines where possible. Returns
     * the id of the message the text starts in (null when Telegram gave none or took none).
     */
    internal suspend fun sendChunked(chatId: Long, text: String, replyTo: Long?): Long? {
        val chunks = chunk(text, MAX_CHARS)
        // A very long reply (e.g. a full audit report) becomes dozens of back-to-back
        // messages, which trips Telegram's per-chat flood limit (429: retry after N) and
        // buries the content. Above MAX_INLINE_CHUNKS, upload the whole thing as a .md
        // document with a short inline preview instead. Falls through to chunked send only
        // if the document upload itself fails.
        if (chunks.size > MAX_INLINE_CHUNKS) trySendReplyAsDocument(chatId, text, replyTo).onSuccess { return it }
        var firstId: Long? = null
        // Track delivery so we can surface a single user-visible error if every fallback
        // for some chunk fails. Silent drops were the root cause of the "model wrote a
        // long reply but Telegram never received it" bug — diagnosing it required
        // pulling logcat instead of seeing the failure in chat.
        var anyChunkFailed = false
        var lastFailure: Throwable? = null
        for ((idx, chunk) in chunks.withIndex()) {
            val html = TelegramHtmlRenderer.render(chunk)
            var sent = sendWithFloodRetry(chatId, html, PARSE_MODE_HTML, if (idx == 0) replyTo else null)
            var err = sent.exceptionOrNull()
            if (err != null) {
                // HTML parse failed (entity split, unclosed tag), or Telegram refused the
                // chunk. Log + retry as plain text. sendWithFloodRetry already honored any
                // 429 retry_after on the HTML attempt. The pre-fix behaviour silently
                // swallowed both branches; we record the exception so a repeat leaves a trail.
                android.util.Log.w(
                    TAG,
                    "sendChunked: HTML send failed for chunk ${idx + 1}/${chunks.size} (len=${html.length} src=${chunk.length}); retrying as plain text",
                    err,
                )
                val plain = TelegramHtmlRenderer.stripHtml(html).ifBlank { chunk }
                sent = sendWithFloodRetry(chatId, plain, null, if (idx == 0) replyTo else null)
                err = sent.exceptionOrNull()
                if (err != null) {
                    android.util.Log.w(
                        TAG,
                        "sendChunked: plain-text fallback also failed for chunk ${idx + 1}/${chunks.size} (len=${plain.length})",
                        err,
                    )
                    anyChunkFailed = true
                    lastFailure = err
                }
            }
            if (idx == 0) firstId = sent.getOrNull()
            // Pace subsequent chunks so a multi-message reply stays under Telegram's per-chat
            // send rate instead of bursting into a 429.
            if (idx < chunks.lastIndex) delay(INTER_CHUNK_DELAY_MS)
        }
        // Surface ONE summary line to the chat so the user knows the reply was clipped.
        // Without this the silent drop looks like a bot freeze and the user keeps
        // re-prompting. Capped diagnostic — just the error class + first line of the
        // message, so the bot token / chat content can't accidentally leak out.
        if (anyChunkFailed) {
            val cls = lastFailure?.javaClass?.simpleName.orEmpty()
            val first = lastFailure?.message?.lineSequence()?.firstOrNull()?.take(120).orEmpty()
            val notice = "⚠️ Reply too long for Telegram and the formatting was rejected by the API." +
                (if (cls.isNotBlank()) " ($cls${if (first.isNotBlank()) ": $first" else ""})" else "") +
                " Ask me to summarise, split the request, or save as a file."
            runCatching {
                client.sendMessage(chatId = chatId, text = notice, parseMode = null)
            }.onFailure {
                android.util.Log.w(TAG, "sendChunked: even the failure notice failed to deliver", it)
            }
        }
        return firstId
    }

    /**
     * Send one Telegram message, honoring a single 429 flood-wait. Succeeds with the sent
     * message's id (null if Telegram gave none) or fails with the last error. On a 429 with
     * retry_after, waits that long (plus a small buffer) and retries once; any other error is
     * returned immediately for the caller's fallback path.
     */
    private suspend fun sendWithFloodRetry(
        chatId: Long,
        text: String,
        parseMode: String?,
        replyToMessageId: Long?,
    ): Result<Long?> {
        try {
            val sent = client.sendMessage(chatId = chatId, text = text, parseMode = parseMode, replyToMessageId = replyToMessageId)
            return Result.success(sent["message_id"]?.jsonPrimitive?.longOrNull)
        } catch (e: TelegramApiException) {
            if (e.errorCode != 429 || e.retryAfterSec == null) return Result.failure(e)
            android.util.Log.w(TAG, "sendWithFloodRetry: 429 flood-wait ${e.retryAfterSec}s; backing off then retrying once")
            delay(e.retryAfterSec * 1000L + 250L)
        } catch (t: Throwable) {
            return Result.failure(t)
        }
        return try {
            val sent = client.sendMessage(chatId = chatId, text = text, parseMode = parseMode, replyToMessageId = replyToMessageId)
            Result.success(sent["message_id"]?.jsonPrimitive?.longOrNull)
        } catch (t: Throwable) { Result.failure(t) }
    }

    /**
     * Save [text] to a temp .md file and upload it as a Telegram document with a short inline
     * preview, instead of fragmenting a huge reply into dozens of flood-prone messages. Succeeds
     * with the id of the preview (else the document) once the document was delivered; fails
     * (temp file cleaned up) so the caller can fall back to chunked send.
     */
    private suspend fun trySendReplyAsDocument(chatId: Long, text: String, replyTo: Long?): Result<Long?> {
        var file: java.io.File? = null
        return try {
            file = java.io.File.createTempFile("rikkahub_reply_", ".md", cacheDir).apply { writeText(text) }
            val preview = text.take(500).let { if (text.length > 500) "$it…" else it }
            val previewId = sendWithFloodRetry(
                chatId,
                "📄 Reply is long (${text.length} chars); the full text is attached as a file below.\n\n$preview",
                null,
                replyTo,
            ).getOrNull()
            val document = client.sendDocument(chatId, file, caption = "Full reply (${text.length} chars)")
            Result.success(previewId ?: document["message_id"]?.jsonPrimitive?.longOrNull)
        } catch (t: Throwable) {
            android.util.Log.w(TAG, "trySendReplyAsDocument: failed, falling back to chunked send", t)
            Result.failure(t)
        } finally {
            try { file?.delete() } catch (_: Throwable) {}
        }
    }

    /** The chat [m] came from, as a turn sees it: replies go under [m]. */
    private fun turnOutputFor(m: TelegramIncomingMessage) = object : TelegramTurnOutput {
        override suspend fun typing() {
            client.sendChatAction(m.chatId, "typing")
        }
        override suspend fun sendMessage(text: String, parseMode: String?) {
            client.sendMessage(m.chatId, text, parseMode = parseMode)
        }
        override suspend fun editMessageText(messageId: Long, text: String, parseMode: String?): Boolean =
            client.editMessageText(m.chatId, messageId, text, parseMode = parseMode) != null
        override suspend fun deleteMessage(messageId: Long) {
            client.deleteMessage(m.chatId, messageId)
        }
        override suspend fun sendChunked(text: String, replyToOwner: Boolean): Long? =
            this@TelegramBotService.sendChunked(m.chatId, text, replyTo = m.messageId.takeIf { replyToOwner })
        override suspend fun setReaction(messageId: Long, emoji: String): Boolean = try {
            client.setMessageReaction(m.chatId, messageId, emoji)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            android.util.Log.w(TAG, "room: reaction $emoji refused", e)
            false
        }
        override suspend fun editPlaceholderHtml(messageId: Long, text: String) =
            editPlaceholderHtmlWithFallback(m.chatId, messageId, text)
        override suspend fun sendApprovalPrompt(tool: UIMessagePart.Tool) = this@TelegramBotService.sendApprovalPrompt(m.chatId, tool)
        override suspend fun startClarify(conversationId: Uuid, tool: UIMessagePart.Tool) =
            this@TelegramBotService.startClarify(m.chatId, conversationId, tool)
        override suspend fun rescueImageFromTurn(conversationId: Uuid, baselineMessageCount: Int): Boolean =
            this@TelegramBotService.tryRescueImageFromTurn(conversationId, baselineMessageCount, m.chatId)
    }

    /** Final-edit helper that mirrors the live edit's HTML-with-fallback behaviour. */
    private suspend fun editPlaceholderHtmlWithFallback(chatId: Long, placeholderId: Long, finalReply: String) {
        val html = TelegramHtmlRenderer.render(finalReply)
        val ok = try {
            client.editMessageText(chatId, placeholderId, html, parseMode = PARSE_MODE_HTML) != null
        } catch (_: Throwable) { false }
        if (!ok) {
            try {
                client.editMessageText(chatId, placeholderId, TelegramHtmlRenderer.stripHtml(html).ifBlank { finalReply }, parseMode = null)
            } catch (_: Throwable) { /* best effort */ }
        }
    }

    internal fun chunk(s: String, n: Int): List<String> = chunkForTelegram(s, n)

    /**
     * Send an inline-keyboard approval prompt for [tool]. The prompt is its OWN Telegram
     * message (not an edit of the streaming placeholder) so the user can scroll between
     * them when the model queues up multiple Pending tools at once.
     *
     * No timeout / watchdog: the user is allowed to take as long as they need to respond
     * (they might be away from the phone for hours). The prompt stays valid until they
     * tap, /stop is sent, the conversation is reset, or the app process restarts.
     */
    // ---- Interactive ask_user (clarify) over Telegram --------------------------------
    //
    // ask_user has no executable body — in-app it's answered via a tappable question card.
    // Over Telegram we mirror the approval flow: render each question's options as an inline
    // keyboard (plus a "type your own answer" button), capture taps via the clr: callback and
    // free-form replies via the message intercept in handleIncoming, then feed the collected
    // answers back through handleToolApproval(answer=…) — the same hook the in-app card uses.
    // Modelled on the Hermes clarify_gateway pattern; questions are asked one at a time.

    private data class ClarifyQuestion(val id: String, val text: String, val options: List<String>)

    private class ClarifyPending(
        val chatId: Long,
        val convId: Uuid,
        val toolCallId: String,
        val questions: List<ClarifyQuestion>,
    ) {
        val answers = LinkedHashMap<String, String>()
        @Volatile
        var currentIdx = 0

        /** He tapped "Other" on it: of two open questions, his text is for this one. */
        @Volatile
        var awaitingText = false
        val askedAtNs: Long = System.nanoTime()

        /** One answer at a time: a tap and a message, or two quick messages, never answer the same question. */
        val answering = Mutex()
        /**
         * message_id of the question currently on screen, so we can clear its keyboard once answered, and
         * so a message older than it is never its answer ([answerByText]). Null when it was not delivered.
         */
        var questionMessageId: Long? = null
    }

    /** Pending clarify prompts keyed by toolCallId; resolved by a button tap or a text reply. */
    private val clarifyPending = java.util.concurrent.ConcurrentHashMap<String, ClarifyPending>()

    private fun parseClarifyQuestions(input: String): List<ClarifyQuestion> {
        val obj = runCatching {
            kotlinx.serialization.json.Json.parseToJsonElement(input.ifBlank { "{}" }).jsonObject
        }.getOrNull() ?: return emptyList()
        val arr = obj["questions"]?.jsonArray ?: return emptyList()
        return arr.mapIndexedNotNull { i, el ->
            val q = (el as? kotlinx.serialization.json.JsonObject) ?: return@mapIndexedNotNull null
            val text = q["question"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: return@mapIndexedNotNull null
            val id = q["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: "q$i"
            val options = q["options"]?.jsonArray
                ?.mapNotNull { it.jsonPrimitive.contentOrNull?.takeIf { o -> o.isNotBlank() } }
                ?: emptyList()
            ClarifyQuestion(id, text, options)
        }
    }

    /** Begin an interactive ask_user prompt over Telegram. If the questions can't be parsed,
     *  deny the call with an "ask in plain text" reason so the turn never hangs. */
    internal suspend fun startClarify(chatId: Long, convId: Uuid, tool: UIMessagePart.Tool) {
        val questions = parseClarifyQuestions(tool.input)
        if (questions.isEmpty()) {
            chatService.handleToolApproval(
                conversationId = convId,
                toolCallId = tool.toolCallId,
                approved = false,
                reason = "ask_user could not be rendered over Telegram. Ask your question in plain reply text instead.",
                toolName = "ask_user",
            )
            return
        }
        // He moved the chat to a crew (/room) while this turn ran. Asked here, the question would sit
        // between him and the crew, so it waits in the app and the chat is free.
        val bound = chatRepo.getByChatId(chatId)?.conversationId
        if (bound != null && bound != convId.toString()) {
            try { client.sendMessage(chatId, QUESTION_IN_THE_APP) } catch (e: Exception) { android.util.Log.w(TAG, "left-behind question notice failed", e) }
            turnJobs[chatId]?.takeIf { conversationOf(it) == convId }?.let { left ->
                turnJobs.remove(chatId, left)
                left.cancel()
            }
            return
        }
        val entry = ClarifyPending(chatId, convId, tool.toolCallId, questions)
        clarifyPending[tool.toolCallId] = entry
        // A message that comes in meanwhile waits for the question's own message id ([answerByText]).
        entry.answering.withLock { sendClarifyQuestion(entry) }
    }

    private suspend fun sendClarifyQuestion(entry: ClarifyPending) {
        val q = entry.questions.getOrNull(entry.currentIdx) ?: run { finalizeClarify(entry); return }
        val header = if (entry.questions.size > 1)
            "❓ <b>Question ${entry.currentIdx + 1}/${entry.questions.size}</b>\n\n" else "❓ "
        val body = header + TelegramHtmlRenderer.escape(q.text)
        val res = if (q.options.isEmpty()) {
            entry.awaitingText = true
            runCatching {
                client.sendMessage(entry.chatId, "$body\n\n<i>Reply with your answer.</i>", parseMode = PARSE_MODE_HTML)
            }.getOrNull()
        } else {
            entry.awaitingText = false
            runCatching {
                client.sendMessage(
                    entry.chatId, "$body\n\n<i>(or type your answer)</i>", parseMode = PARSE_MODE_HTML,
                    replyMarkup = buildClarifyKeyboard(entry.toolCallId, entry.currentIdx, q.options),
                )
            }.getOrNull()
        }
        entry.questionMessageId = res?.get("message_id")?.jsonPrimitive?.longOrNull
    }

    private suspend fun handleClarifyCallback(cq: TelegramCallbackQuery) {
        val parts = cq.data.removePrefix(CLARIFY_CB_PREFIX).split(":", limit = 3)
        if (parts.size != 3) { client.answerCallbackQuery(cq.callbackQueryId, "malformed"); return }
        val qIdx = parts[0].toIntOrNull()
        val sel = parts[1]
        val toolCallId = resolveCallbackToolCallId(parts[2])
            ?: run { client.answerCallbackQuery(cq.callbackQueryId, "question expired"); return }
        val entry = clarifyPending[toolCallId]
        if (entry == null) { client.answerCallbackQuery(cq.callbackQueryId, "question expired"); return }
        entry.answering.withLock {
            if (stillAsked(entry)) answerByButton(cq, entry, qIdx, sel)
            else client.answerCallbackQuery(cq.callbackQueryId, APPROVAL_ALREADY_HANDLED)
        }
    }

    /** A tap on one of [entry]'s buttons: option [sel] of question [qIdx], or "o" for "Other". */
    private suspend fun answerByButton(cq: TelegramCallbackQuery, entry: ClarifyPending, qIdx: Int?, sel: String) {
        if (qIdx != entry.currentIdx) { client.answerCallbackQuery(cq.callbackQueryId, "already answered"); return }
        val q = entry.questions.getOrNull(entry.currentIdx)
            ?: run { client.answerCallbackQuery(cq.callbackQueryId, "done"); return }
        if (sel == "o") {
            entry.awaitingText = true
            client.answerCallbackQuery(cq.callbackQueryId, "Type your answer")
            runCatching {
                client.sendMessage(
                    entry.chatId,
                    "✍️ Type your answer for: <i>${TelegramHtmlRenderer.escape(q.text)}</i>",
                    parseMode = PARSE_MODE_HTML,
                )
            }
            return
        }
        val chosen = sel.toIntOrNull()?.let { q.options.getOrNull(it) }
        if (chosen == null) { client.answerCallbackQuery(cq.callbackQueryId, "unknown option"); return }
        client.answerCallbackQuery(cq.callbackQueryId, "✓ ${chosen.take(28)}")
        recordAndAdvance(entry, q, chosen)
    }

    /**
     * Takes [m] as the answer to the question open in its chat, with or without buttons. True when it
     * was dealt with here: the caller must NOT then treat it as a new prompt.
     */
    private suspend fun tryResolveClarifyText(m: TelegramIncomingMessage, refusal: String?): Boolean {
        val entry = openClarifyFor(m.chatId) ?: return false
        return entry.answering.withLock { answerByText(entry, m, refusal) }
    }

    /**
     * [m] while [entry] is open, one message or tap at a time. It answers the current question only
     * when he can have seen that question: Telegram numbers a chat's messages in order, so his must
     * have a higher number. An older one (sent while the agent worked, held for its album, or typed
     * right behind the answer to the question before) stays an ordinary message that waits its turn.
     */
    private suspend fun answerByText(entry: ClarifyPending, m: TelegramIncomingMessage, refusal: String?): Boolean {
        // While this one waited for its place, a /stop may have ended the turn, or the message before
        // it may have answered the last question.
        if (!stillAsked(entry)) return overtakenByCommand(m)
        val q = entry.questions.getOrNull(entry.currentIdx) ?: return overtakenByCommand(m)
        val askedIn = entry.questionMessageId
        if (askedIn != null && m.messageId <= askedIn) return overtakenByCommand(m)
        // Sent after a /stop, /new or /room that came after the question: that command is ending the
        // question right now, and this is his next request.
        val ender = turnEnders[m.chatId]
        if (askedIn != null && ender != null && ender > askedIn && m.messageId > ender) return false
        // Only he answers a question his turn asked: from any other chat it is refused ([refusal]
        // set), and the question keeps waiting for him.
        if (refusal != null) {
            try { client.sendMessage(m.chatId, refusal) } catch (e: Exception) { android.util.Log.w(TAG, "clarify refusal failed", e) }
            return true
        }
        // It never reached him (the send failed): it is asked again, and his message is no answer to it.
        if (askedIn == null) {
            sendClarifyQuestion(entry)
            if (entry.questionMessageId == null) return false
            sendClarifyNote(m, QUESTION_STILL_OPEN)
            return true
        }
        // A photo, a file or a voice note is no answer: the question stays, and he is told.
        if (m.text.isBlank()) {
            sendClarifyNote(m, if (q.options.isEmpty()) ANSWER_FIRST_TYPED else ANSWER_FIRST)
            return true
        }
        entry.awaitingText = false
        recordAndAdvance(entry, q, m.text.trim())
        // Its text is the answer; what came with the text is not lost without a word.
        if (m.photoFileIds.isNotEmpty() || m.attachments.isNotEmpty()) sendClarifyNote(m, ANSWER_TEXT_ONLY)
        return true
    }

    /**
     * The question his next message in [chatId] answers: the one he tapped "Other" on, else the one
     * asked first; null when none is open. One answered in the app, or gone with its turn, is dropped
     * here: it must not swallow a new request.
     */
    private suspend fun openClarifyFor(chatId: Long): ClarifyPending? = clarifyPending.values
        .filter { it.chatId == chatId && stillAsked(it) && it.currentIdx < it.questions.size }
        .minWithOrNull(compareBy<ClarifyPending>({ !it.awaitingText }, { it.askedAtNs }))

    /** Whether [entry]'s turn still waits for the answer; one that does not is forgotten. */
    private suspend fun stillAsked(entry: ClarifyPending): Boolean {
        if (chatService.isToolApprovalPending(entry.convId, entry.toolCallId)) return true
        clarifyPending.remove(entry.toolCallId, entry)
        return false
    }

    /**
     * Asks a question of [convId]'s again when the chat waits for its answer but the bot does not know
     * of it: the app was killed since, or the turn that asked was not started from here. His message
     * would only wait behind it. It is not taken as the answer (he may never have seen the question,
     * and earlier answers of a longer card are gone), so he is told it was not used. Called by the
     * turn that holds the chat, so no other turn of this chat is about to ask it. True when the
     * question reached him; if not, his message goes the ordinary way.
     */
    private suspend fun askOpenQuestionAgain(m: TelegramIncomingMessage, convId: Uuid): Boolean {
        val tool = chatService.getConversationFlow(convId).value.currentMessages
            .flatMap { it.parts.filterIsInstance<UIMessagePart.Tool>() }
            .firstOrNull { it.isPending && it.toolName == "ask_user" && !clarifyPending.containsKey(it.toolCallId) }
            ?: return false
        startClarify(m.chatId, convId, tool)
        if (clarifyPending[tool.toolCallId]?.questionMessageId == null) return false
        sendClarifyNote(m, QUESTION_STILL_OPEN)
        return true
    }

    /** A short note under [m] about the open question; a failed send only logs. */
    private suspend fun sendClarifyNote(m: TelegramIncomingMessage, text: String) {
        try {
            client.sendMessage(chatId = m.chatId, text = text, replyToMessageId = m.messageId)
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (e: Exception) {
            android.util.Log.w(TAG, "clarify note failed", e)
        }
    }

    private suspend fun recordAndAdvance(entry: ClarifyPending, q: ClarifyQuestion, answer: String) {
        // An answer from his own private chat marks it his again before the turn resumes.
        markIfOwnerDirectChat(entry.chatId, entry.convId)
        entry.answers[q.id] = answer
        // Clear the just-answered question's inline keyboard and show what was picked, so the
        // buttons don't linger looking still-tappable. Editing the text without a replyMarkup
        // removes the keyboard.
        entry.questionMessageId?.let { msgId ->
            runCatching {
                client.editMessageText(
                    entry.chatId,
                    msgId,
                    "❓ ${TelegramHtmlRenderer.escape(q.text)}\n→ <b>${TelegramHtmlRenderer.escape(answer)}</b>",
                    parseMode = PARSE_MODE_HTML,
                )
            }
        }
        entry.currentIdx++
        if (entry.currentIdx < entry.questions.size) sendClarifyQuestion(entry) else finalizeClarify(entry)
    }

    /** Hands the answers to the waiting turn. The entry goes once the turn no longer waits ([stillAsked]). */
    private fun finalizeClarify(entry: ClarifyPending) {
        val answerJson = buildJsonObject {
            put("answers", buildJsonObject {
                entry.questions.forEach { q ->
                    put(q.id, kotlinx.serialization.json.JsonPrimitive(entry.answers[q.id] ?: ""))
                }
            })
        }.toString()
        chatService.handleToolApproval(
            conversationId = entry.convId,
            toolCallId = entry.toolCallId,
            approved = true,
            answer = answerJson,
            toolName = "ask_user",
        )
    }

    /**
     * Per chat, the message number of the last /stop, /new or /room that ends what came before it, noted
     * as the update is handed out: before the command, or any message behind it, has done anything
     * ([dispatchUpdates]). They all run side by side, so only this tells a message which side of the
     * command it is on ([answerByText]).
     */
    private val turnEnders = java.util.concurrent.ConcurrentHashMap<Long, Long>()

    private fun noteTurnEnder(cfg: me.rerere.rikkahub.data.telegram.TelegramBotConfig, m: TelegramIncomingMessage) {
        val sender = m.senderId ?: return
        if (!isTelegramCommand(m) || !endsRunningTurn(m.text)) return
        if (!isTelegramSenderAllowed(sender, m.chatId, cfg.whitelist)) return
        if (builtInRefused(commandAndArgument(m.text).first, m.chatId, cfg.ownerChatId())) return
        turnEnders.merge(m.chatId, m.messageId) { noted, new -> maxOf(noted, new) }
    }

    /** [m] ended nothing after all (over the rate limit, or a /room that leads nowhere): an open question takes his answer as before. */
    internal fun takeBackTurnEnder(m: TelegramIncomingMessage) {
        turnEnders.remove(m.chatId, m.messageId)
    }

    /**
     * [m] is no answer to the question it waited for: false, and it goes on as an ordinary message. But
     * when a /stop, /new or /room came after it, it is what those drop: it does not start anything
     * now, and he is told. True then.
     */
    private suspend fun overtakenByCommand(m: TelegramIncomingMessage): Boolean {
        val ender = turnEnders[m.chatId] ?: return false
        if (m.messageId > ender) return false
        tellNotProcessed(m)
        return true
    }

    /** Drops the questions of a chat whose turn was ended (/stop, /new, /room) or that the bot left. */
    internal fun clearClarifyForChat(chatId: Long) {
        clarifyPending.values.removeAll { it.chatId == chatId }
    }

    /**
     * P9d - a fresh card for every tool in this chat's conversation still waiting for an OK (the old
     * cards may have scrolled away or been answered elsewhere). Returns how many were sent.
     */
    internal suspend fun resendPendingApprovals(chatId: Long): Int {
        val mapping = chatRepo.getByChatId(chatId) ?: return 0
        val convId = runCatching { Uuid.parse(mapping.conversationId) }
            .onFailure { android.util.Log.w(TAG, "pending: bad conversation id for chat $chatId", it) }
            .getOrNull() ?: return 0
        chatService.initializeConversation(convId)
        val pending = chatService.getConversationFlow(convId).value.currentMessages.lastOrNull()?.parts
            ?.filterIsInstance<UIMessagePart.Tool>()
            ?.filter { it.approvalState is me.rerere.ai.ui.ToolApprovalState.Pending }
            .orEmpty()
        pending.forEach { sendApprovalPrompt(chatId, it) }
        return pending.size
    }

    /**
     * Whether the conversation bound to [chatId] holds outside text he has not cleared
     * (ShellRisk.untrustedSourceInChat): its approval card then offers "Allow + trust chat".
     */
    private suspend fun chatHasOutsideText(chatId: Long): Boolean {
        val conversationId = chatRepo.getByChatId(chatId)?.conversationId ?: return false
        return try {
            val messages = chatService.getConversationFlow(Uuid.parse(conversationId)).value.currentMessages
            me.rerere.rikkahub.data.ai.tools.ShellRisk.untrustedSourceInChat(messages) != null
        } catch (e: IllegalArgumentException) {
            android.util.Log.w(TAG, "approval card: bad conversation id for chat $chatId", e)
            false
        }
    }

    private suspend fun sendApprovalPrompt(
        chatId: Long,
        tool: UIMessagePart.Tool,
    ) {
        // MCP control tools render their args via a redacting helper so Authorization /
        // X-Api-Key / Cookie values never reach the chat. Workflow_* tools render their
        // approval message in human-readable form via WorkflowApprovalRenderer (with key-name
        // redaction for token / password / private_key etc). Any tool the renderers don't
        // recognise falls back to the generic args display.
        val mcpRendered: String? = runCatching {
            val parsed = kotlinx.serialization.json.Json.parseToJsonElement(
                tool.input.ifBlank { "{}" }
            ) as? kotlinx.serialization.json.JsonObject
            parsed?.let {
                me.rerere.rikkahub.data.ai.mcp.control.McpApprovalRenderer.render(tool.toolName, it)
            }
        }.getOrNull()
        // Workflow_* mutators render their args in plain multi-line form ("Create workflow X / When: … / Do: …").
        // The plain variant is then escaped + wrapped in <pre> by the standard path, so the
        // existing approval-card chrome stays consistent across tools.
        val workflowRendered: String? = runCatching {
            if (me.rerere.rikkahub.workflow.tools.WorkflowApprovalRenderer.isWorkflowTool(tool.toolName)
                && tool.toolName !in setOf("workflow_list", "workflow_get")) {
                me.rerere.rikkahub.workflow.tools.WorkflowApprovalRenderer.renderPlain(
                    tool.toolName, tool.input.ifBlank { "{}" },
                )
            } else null
        }.getOrNull()
        // U2 - the card asks in one plain sentence, and a screen call first shows where it will touch.
        val sentence = me.rerere.rikkahub.service.approvalSentenceFor(this, tool)
        ApprovalCrops.fileFor(this, tool.toolCallId)?.let { picture ->
            runCatching { client.sendPhoto(chatId, picture, caption = sentence.text) }
                .onFailure { android.util.Log.w(TAG, "approval picture send failed", it) }
        }
        val plan = planApprovalCard(tool.toolName, tool.input, workflowRendered ?: mcpRendered, sentence)
        // Arguments too long for one message go first as a file, so the card never sits over
        // arguments the user cannot see. If the file cannot be sent, no buttons are offered.
        plan.attachment?.let { args ->
            val sent = runCatching {
                val file = java.io.File(cacheDir, "approval-${System.currentTimeMillis()}.json")
                try {
                    file.writeText(args)
                    client.sendDocument(chatId, file, caption = "Full arguments for ${tool.toolName}")
                } finally {
                    file.delete()
                }
            }.onFailure { android.util.Log.w(TAG, "approval arguments send failed", it) }.isSuccess
            if (!sent) {
                runCatching {
                    client.sendMessage(
                        chatId = chatId,
                        text = "⚠️ ${tool.toolName} needs approval, but its arguments could not be " +
                            "shown here. Approve or deny it in the app.",
                    )
                }
                return
            }
        }
        val text = plan.html
        val keyboard = buildApprovalKeyboard(
            tool.toolCallId,
            tool.toolName,
            hostGrant = me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults.hostGrantOffered(tool),
            outsideText = chatHasOutsideText(chatId),
        )
        val res = try {
            client.sendMessage(
                chatId = chatId,
                text = text,
                parseMode = PARSE_MODE_HTML,
                replyMarkup = keyboard,
            )
        } catch (e: Throwable) {
            android.util.Log.w(TAG, "approval prompt send failed; retrying as plain text", e)
            // A rendering problem (markup the API rejects) must not cost the user the card.
            runCatching {
                client.sendMessage(chatId = chatId, text = TelegramHtmlRenderer.stripHtml(text), replyMarkup = keyboard)
            }.onFailure { android.util.Log.w(TAG, "plain approval prompt send failed", it) }.getOrNull()
        }
        if (res == null) {
            // No card reached the chat. Say so: the turn is parked on a tap that cannot come.
            runCatching {
                client.sendMessage(
                    chatId = chatId,
                    text = "⚠️ ${tool.toolName} needs approval, but the approval card could not be sent. " +
                        "Approve or deny it in the app, or send /stop.",
                )
            }
            return
        }
        val msgId = res.get("message_id")?.jsonPrimitive?.longOrNull
        if (msgId != null) {
            ApprovalPromptRegistry.register(tool.toolCallId, chatId, msgId)
        }
    }

    /**
     * Handle a /model provider-picker tap (step 1 of the two-step flow). Resolves the
     * token → provider id, then re-renders the message in place as that provider's
     * model list with a "← Back to providers" footer button. PROVIDER_CB_BACK fires
     * a re-render in the other direction.
     *
     * This callback is the second-half of the issue-#1 fix — without it the user can't
     * see any models after picking a provider.
     */
    private suspend fun handleProviderPickCallback(cq: TelegramCallbackQuery) {
        val s = settingsStore.settingsFlow.value
        val assistant = assistantForChat(cq.chatId, s)
        val effectiveModelId = assistant.chatModelId ?: s.chatModelId
        val enabledProviders = s.providers
            .filter { it.enabled }
            .filter { p -> p.models.any { it.type == me.rerere.ai.provider.ModelType.CHAT } }
        val currentPair = enabledProviders
            .flatMap { p -> p.models.map { p to it } }
            .firstOrNull { (_, m) -> m.id == effectiveModelId }
        val currentHeader = if (currentPair != null) {
            val name = currentPair.second.displayName.ifBlank { currentPair.second.modelId }
            "🧠 Current model: <b>${TelegramHtmlRenderer.escape(name)}</b> (${TelegramHtmlRenderer.escape(currentPair.first.name)})\n\n"
        } else "🧠 Current model: <i>not set</i>\n\n"

        if (cq.data == PROVIDER_CB_BACK) {
            // Re-render step 1. Drop stale model tokens; keep provider tokens valid so
            // the new keyboard's buttons still resolve.
            ModelPickRegistry.clear()
            client.answerCallbackQuery(cq.callbackQueryId, "")
            try {
                client.editMessageText(
                    cq.chatId,
                    cq.messageId,
                    currentHeader + "Tap a provider to see its models:",
                    parseMode = PARSE_MODE_HTML,
                    replyMarkup = buildProviderKeyboard(enabledProviders, currentPair?.first?.id),
                )
            } catch (e: Throwable) {
                android.util.Log.w(TAG, "handleProviderPickCallback: back-to-providers edit failed", e)
            }
            return
        }

        // Parse `mdp:<token>[:<page>]`. Page absent → 0 (initial provider tap).
        // Page present → user tapped Prev/Next from the model list.
        val rest = cq.data.removePrefix(PROVIDER_CB_PREFIX)
        val parts = rest.split(":", limit = 2)
        val token = parts[0]
        val requestedPage = parts.getOrNull(1)?.toIntOrNull() ?: 0
        val providerId = ProviderPickRegistry.resolve(token) ?: run {
            client.answerCallbackQuery(cq.callbackQueryId, "model picker has expired — send /model again")
            return
        }
        val provider = enabledProviders.firstOrNull { it.id.toString() == providerId } ?: run {
            client.answerCallbackQuery(cq.callbackQueryId, "provider no longer available")
            return
        }
        val providerModels = provider.models
            .filter { it.type == me.rerere.ai.provider.ModelType.CHAT }
            .map { provider to it }
        if (providerModels.isEmpty()) {
            client.answerCallbackQuery(cq.callbackQueryId, "no chat models in ${provider.name}")
            return
        }
        // Clamp page to valid range — guards against stale Prev/Next callbacks if the
        // model list shrunk between renders (provider rotated keys, etc.).
        val totalPages = maxOf(1, (providerModels.size + MODEL_PICKER_PAGE_SIZE - 1) / MODEL_PICKER_PAGE_SIZE)
        val page = requestedPage.coerceIn(0, totalPages - 1)
        // Reset model tokens — every page render mints fresh ones; old tokens from the
        // previous page (or the previous provider) won't resolve.
        ModelPickRegistry.clear()
        client.answerCallbackQuery(cq.callbackQueryId, "")
        val newText = buildModelPickerText(
            currentHeader = currentHeader,
            providerName = provider.name,
            modelCount = providerModels.size,
            page = page,
        )
        val keyboard = buildModelKeyboard(
            allModels = providerModels,
            page = page,
            providerToken = token,
            currentModelId = effectiveModelId,
            showBackButton = enabledProviders.size >= 2,
        )
        try {
            client.editMessageText(cq.chatId, cq.messageId, newText, parseMode = PARSE_MODE_HTML, replyMarkup = keyboard)
        } catch (e: Throwable) {
            android.util.Log.w(TAG, "handleProviderPickCallback: model-list edit failed", e)
        }
    }

    /**
     * Handle a /model picker tap. Looks the short token up in [ModelPickRegistry],
     * switches the current assistant's chatModelId to the resolved model, and rewrites
     * the picker message in place to show the new selection.
     */
    private suspend fun handleModelPickCallback(cq: TelegramCallbackQuery) {
        val token = cq.data.removePrefix(MODEL_CB_PREFIX)
        val modelId = ModelPickRegistry.resolve(token) ?: run {
            client.answerCallbackQuery(cq.callbackQueryId, "model picker has expired — send /model again")
            return
        }
        val s = settingsStore.settingsFlow.value
        val assistant = assistantForChat(cq.chatId, s)
        val match = s.providers.flatMap { p -> p.models.map { p to it } }
            .firstOrNull { (_, m) -> m.id.toString() == modelId }
        if (match == null) {
            client.answerCallbackQuery(cq.callbackQueryId, "model no longer available")
            return
        }
        val (provider, model) = match
        // Its crew members that ran on the old model follow ([withAssistantModel]).
        settingsStore.update { settings -> settings.withAssistantModel(assistant.id, model.id) }
        val name = model.displayName.ifBlank { model.modelId }
        client.answerCallbackQuery(cq.callbackQueryId, "✅ $name")
        try {
            val newText = buildString {
                append("🔄 Switched to <b>")
                append(TelegramHtmlRenderer.escape(name))
                append("</b> (")
                append(TelegramHtmlRenderer.escape(provider.name))
                append(")")
            }
            client.editMessageText(cq.chatId, cq.messageId, newText, parseMode = PARSE_MODE_HTML)
        } catch (e: Throwable) {
            android.util.Log.w(TAG, "handleModelPickCallback: switched-confirmation edit failed", e)
        }
    }

    /**
     * Handle a callback_query (inline-keyboard button tap). Whitelisted users only —
     * unauthorised taps are still acked (so Telegram clears the button spinner and stops
     * retrying the delivery) but no work is done. callback_data format:
     * "apv:<scope>:<toolCallId>" / "mdl:<token>" / "mdp:<token>" / "dfix:<id>".
     */
    internal suspend fun handleCallbackQuery(
        cfg: me.rerere.rikkahub.data.telegram.TelegramBotConfig,
        cq: TelegramCallbackQuery,
    ) {
        val cbStartMs = System.currentTimeMillis()
        android.util.Log.i(TAG, "cb:${cq.callbackQueryId} START data=${cq.data} chat=${cq.chatId}")
        val sender = cq.senderId
        // A button press needs a whitelisted PERSON: a whitelisted group chat lets its members
        // talk to the bot, not approve tools or change its model.
        if (!isAuthorizedCallbackSender(sender, cfg.whitelist)) {
            android.util.Log.w(TAG, "handleCallbackQuery: dropping non-whitelisted sender=$sender chat=${cq.chatId}")
            // ALWAYS ack, even when dropping. Spec requires answerCallbackQuery within
            // ~15 s or Telegram resends the tap multiple times — without this ack the
            // bot wastes a getUpdates round-trip on every retry. There is no probe-defence
            // value in withholding the ack: Telegram only routes callback_query updates
            // to the bot that produced the keyboard, so non-whitelisted taps cannot be
            // adversarial scans from outside.
            runCatching { client.answerCallbackQuery(cq.callbackQueryId) }
            return
        }
        // Outside his own chat only an approval card's buttons are answered (his decision,
        // 2026-12-03); any other button, one added later included, is his alone.
        if (telegramCallbackRefused(cq.data, cq.chatId, cfg.ownerChatId())) {
            try {
                client.answerCallbackQuery(cq.callbackQueryId, ownerOnlyText(ONLY_OWNER_MAY_USE, cfg.ownerChatId()))
            } catch (e: Exception) {
                android.util.Log.w(TAG, "handleCallbackQuery: refusal ack failed", e)
            }
            return
        }
        // Dispatch by callback_data prefix. New keyboard surfaces (model picker, etc.)
        // get their own prefix so the parsing branches stay small.
        when {
            cq.data.startsWith(MODEL_CB_PREFIX) -> {
                handleModelPickCallback(cq); return
            }
            cq.data.startsWith(PROVIDER_CB_PREFIX) -> {
                handleProviderPickCallback(cq); return
            }
            cq.data.startsWith(DOCTOR_FIX_CONFIRM_CB_PREFIX) -> {
                handleDoctorFixConfirmCallback(cq); return
            }
            cq.data.startsWith(DOCTOR_FIX_CANCEL_CB_PREFIX) -> {
                handleDoctorFixCancelCallback(cq); return
            }
            cq.data.startsWith(DOCTOR_FIX_CB_PREFIX) -> {
                handleDoctorFixCallback(cq); return
            }
            cq.data.startsWith(CLARIFY_CB_PREFIX) -> {
                handleClarifyCallback(cq); return
            }
            cq.data.startsWith(APPROVAL_CB_PREFIX) -> {
                // Falls through to the approval-handling block below.
            }
            else -> {
                client.answerCallbackQuery(cq.callbackQueryId, "unknown action")
                return
            }
        }
        // Parse "apv:<scope>:<toolCallId>"
        val parts = cq.data.split(":", limit = 3)
        if (parts.size != 3) {
            client.answerCallbackQuery(cq.callbackQueryId, "malformed approval callback")
            return
        }
        val scopeChar = parts[1]
        // A long id travels as a short in-memory token (see callbackIdFor); one from before a
        // restart cannot be resolved, and the call can still be answered in the app.
        val toolCallId = resolveCallbackToolCallId(parts[2]) ?: run {
            client.answerCallbackQuery(cq.callbackQueryId, "This card has expired - answer it in the app")
            return
        }

        // Find the active conversation for this chat.
        val mapping = chatRepo.getByChatId(cq.chatId) ?: run {
            client.answerCallbackQuery(cq.callbackQueryId, "no active conversation")
            return
        }
        val convId = runCatching { Uuid.parse(mapping.conversationId) }.getOrNull() ?: run {
            client.answerCallbackQuery(cq.callbackQueryId, "could not resolve conversation")
            return
        }

        // Hydrate the in-memory ChatService session from disk if it's blank (post-restart
        // path). Without this the lookup below would miss the Pending tool persisted
        // before the restart, and the subsequent handleToolApproval write would
        // OVERWRITE the persisted state with empty content (silent data loss). The
        // ensureHydrated helper is idempotent on already-populated sessions.
        chatService.ensureHydrated(convId)

        // Serialise concurrent taps for THIS toolCallId so two whitelisted users hitting
        // different scope buttons within ~50ms can't both pass the isPending check, both
        // call handleToolApproval, and have the second cancel() interrupt the first's
        // resume — the recorded scope would flip silently. The mutex serves as an atomic
        // guard around (read-state, decide, mutate) so only one tap actually applies.
        val approvalMutex = approvalMutexFor(toolCallId)
        approvalMutex.withLock {
            // Look up the tool to recover its name (callback_data only carries the call id).
            // The pending part first: a provider can reuse an id across steps, and the first
            // match would then be an executed call that answers "already resolved" forever.
            val tools = chatService.getConversationFlow(convId).value
                .currentMessages.flatMap { it.parts.filterIsInstance<UIMessagePart.Tool>() }
            val tool = me.rerere.rikkahub.service.chat.pendingToolForGrant(tools, toolCallId)
                ?: tools.firstOrNull { it.toolCallId == toolCallId }
            val toolName = tool?.toolName ?: ""
            if (tool == null) {
                client.answerCallbackQuery(cq.callbackQueryId, "tool no longer active")
                return@withLock
            }
            if (!tool.isPending) {
                client.answerCallbackQuery(cq.callbackQueryId, APPROVAL_ALREADY_HANDLED)
                return@withLock
            }

            val decision = approvalDecisionForCallback(scopeChar) ?: run {
                // Includes "Always" from a card sent before Telegram stopped offering it: the tool
                // stays pending so another button (or the app) can answer it.
                client.answerCallbackQuery(
                    cq.callbackQueryId,
                    "Always isn't available on Telegram - choose Allow or Allow for this chat",
                )
                return@withLock
            }
            // What the tap was answered with: the decision's label, or what "Allow + trust chat"
            // actually did when the chat could not be trusted. The card is edited to say the same.
            var label = decision.label

            // Ack the tap FIRST so Telegram's button spinner clears immediately. If we
            // ack only after handleToolApproval (which cancels prior generation, mutates
            // state, and triggers a fresh resume — non-trivial latency) the spinner sits
            // for the full mutation duration; the tap looks unregistered and the user
            // double-taps. A tap that may not approve this call is answered and leaves the
            // card pending.
            val ackStart = System.currentTimeMillis()
            val applied = applyTelegramApprovalTap(
                chatService, convId, toolCallId, toolName, decision, fromChatId = cq.chatId, ownerChatId = cfg.ownerChatId(),
            ) { answer ->
                label = answer
                client.answerCallbackQuery(cq.callbackQueryId, answer)
                android.util.Log.i(TAG, "cb:${cq.callbackQueryId} ACKED in ${System.currentTimeMillis() - ackStart} ms (total ${System.currentTimeMillis() - cbStartMs} ms since START)")
            }
            if (!applied) return@withLock
            // Fire the edit on a separate coroutine so handleCallbackQuery returns
            // immediately. Without this, the second tap arriving on a different card was
            // hitting Telegram's per-chat rate limit because edit-A was still in flight
            // while ack-B was being requested. The Mutex(toolCallId) is per-tool-call so
            // releasing it here is safe — there are no more state-sensitive operations.
            val newText = buildString {
                append("<b>")
                append(TelegramHtmlRenderer.escape(label))
                append("</b>\n")
                append("Tool: <code>")
                append(TelegramHtmlRenderer.escape(toolName))
                append("</code>")
            }
            // The bot's own coroutine scope (qualified: the approval's scope is also called scope).
            this@TelegramBotService.scope.launch {
                try {
                    val editStart = System.currentTimeMillis()
                    client.editMessageText(cq.chatId, cq.messageId, newText, parseMode = PARSE_MODE_HTML)
                    android.util.Log.i(TAG, "cb:${cq.callbackQueryId} EDITED in ${System.currentTimeMillis() - editStart} ms (total ${System.currentTimeMillis() - cbStartMs} ms since START)")
                } catch (e: Throwable) {
                    android.util.Log.w(TAG, "cb:${cq.callbackQueryId} EDIT FAILED: ${e.message ?: e::class.simpleName}", e)
                }
            }
            ApprovalPromptRegistry.clear(toolCallId)
            // Drop the per-toolCallId mutex once we've acted on it. Successive taps would
            // hit the isPending early-out anyway, but no need to keep the entry around.
            approvalMutexes.remove(toolCallId)
        }
        android.util.Log.i(TAG, "cb:${cq.callbackQueryId} END after ${System.currentTimeMillis() - cbStartMs} ms")
    }

    companion object {
        const val TAG = "TelegramBotService"
        const val CHANNEL_ID = "rikkahub_telegram_bot"
        const val NOTIF_ID = 0xA1B2

        /** The one "can't reach Telegram; it keeps trying" notice, replaced in place. */
        const val UNREACHABLE_NOTICE_ID = 0xA1B3

        /** The one "something else is using your bot" notice (409 Conflict), replaced in place. */
        const val CONFLICT_NOTICE_ID = 102

        /** 409s in a row before that notice goes up (about two and a half minutes of back-off). */
        const val CONFLICT_NOTICE_AFTER = 5

        /**
         * A getUpdates error only he can fix (token revoked or wrong, bot deleted): the bot
         * switches itself off. Anything else, a 409 Conflict included, is retried.
         */
        fun pollErrorEndsBot(errorCode: Int): Boolean = errorCode == 401 || errorCode == 404

        /** The conflict notice goes up once per run of 409s, at the [CONFLICT_NOTICE_AFTER]-th. */
        fun postsConflictNotice(conflictsInARow: Int): Boolean = conflictsInARow == CONFLICT_NOTICE_AFTER

        /** A real answer after [conflictsBefore] 409s in a row takes the notice down when it went up. */
        fun clearsConflictNotice(conflictsBefore: Int): Boolean = conflictsBefore >= CONFLICT_NOTICE_AFTER

        /**
         * Wait before the next poll after [consecutiveErrors] failed ones: 5 s, 10 s, 20 s, 40 s,
         * 80 s, then every 2 minutes. Shorter than the stall checker's threshold, so a long run
         * of 409s (each one an answer from Telegram) never reads as a dead loop.
         */
        fun pollBackoffMs(consecutiveErrors: Int): Long {
            val base = 5_000L
            val cap = 120_000L
            if (consecutiveErrors <= 0) return base
            val shift = (consecutiveErrors - 1).coerceAtMost(20)
            val computed = base shl shift
            return computed.coerceAtMost(cap)
        }

        // Telegram's HARD per-message limit is 4096. We chunk at 3500 (was 4000) because
        // chunks are markdown-rendered to HTML downstream and the rendered HTML can be
        // LONGER than the source: `**foo**` (7) → `<b>foo</b>` (10), a single `[text](url)`
        // can swell by 12+ chars per occurrence, and there's no upper bound on
        // markdown→HTML expansion in pathological cases. A 4000-char chunk packed with
        // bold + headers (e.g. a 25-paragraph story with `**Paragraph N:**` lines) easily
        // pushed Telegram over the 4096 cap and got 400 MESSAGE_TOO_LONG, then the
        // try-catches silently swallowed both the HTML and stripped-text retries leaving
        // the user with no message at all. 3500 leaves ~600 bytes of headroom — enough
        // for typical markdown-heavy text without making chunks needlessly small.
        const val MAX_CHARS = 3500

        /** Above this many chunks a reply is uploaded as a .md document instead of dozens of
         *  back-to-back messages (which trip Telegram's per-chat flood limit, 429 retry_after). */
        const val MAX_INLINE_CHUNKS = 6

        /** Made documents sent back after one turn, at most. */
        const val MAX_MADE_DOCUMENTS_PER_TURN = 5

        /**
         * The most his voice notes may take to transcribe before the turn goes on without them:
         * whisper's own run, then the cloud service when whisper fails, with room for staging and a
         * second piece.
         */
        const val VOICE_TRANSCRIBE_TIMEOUT_MS = 15L * 60 * 1000

        /** The Bot API's sendDocument upload limit. */
        const val MAX_TELEGRAM_DOCUMENT_BYTES = 50L * 1024 * 1024

        /** Pause between chunked messages so a multi-part reply stays under Telegram's per-chat
         *  send rate and doesn't flood into a 429. */
        const val INTER_CHUNK_DELAY_MS: Long = 400L

        /** How long an activeHandleIncomingConvs entry lingers after handleIncoming exits.
         *  The external generation-done pump can land its collect lambda AFTER the finally
         *  has removed the marker, on fast (sub-second) generations. Keeping the marker
         *  for an extra 5 seconds covers any realistic pump scheduling latency without
         *  blocking legitimate sub-agent wake messages from going through after that. */
        const val ACTIVE_INCOMING_LINGER_MS: Long = 5_000L

        /**
         * How long to keep the CPU awake after a poll returns with the screen off: long
         * enough to hand off what arrived, or just long enough to send the next poll when
         * nothing did (the device must not fall asleep with no request outstanding, or
         * messages wait for some unrelated wake-up). Zero with the screen on.
         */
        fun pollWakeLockMs(isInteractive: Boolean?, updateCount: Int): Long = when {
            isInteractive == true -> 0L
            updateCount > 0 -> DISPATCH_WAKELOCK_MS
            else -> NEXT_POLL_WAKELOCK_MS
        }

        /** How long the dispatch lock may hold the CPU while what arrived is handed off. */
        const val DISPATCH_WAKELOCK_MS: Long = 60_000L

        /** Enough to send the next long poll after an empty one. */
        const val NEXT_POLL_WAKELOCK_MS: Long = 3_000L

        /** Initial placeholder text the bot posts before streaming begins. */
        const val STREAM_PLACEHOLDER = "..."

        /** The bot's reaction on a message that waits for the turn before it (one of Telegram's reaction emoji). */
        const val QUEUED_REACTION = "👀"

        /** Under a follow-up that never got its turn (given up, stopped, or the bot went away). */
        const val QUEUED_NOT_PROCESSED = "⚠️ This message was not processed. Please send it again."

        /** Under a photo, a file or a voice note sent while a question with buttons is open. */
        const val ANSWER_FIRST = "Please answer the question above first: tap a button or type your answer. /stop drops it."

        /** The same for a question without buttons. */
        const val ANSWER_FIRST_TYPED = "Please answer the question above first: type your answer. /stop drops it."

        /** Under an answer that came with a photo or a file. */
        const val ANSWER_TEXT_ONLY = "I took your text as the answer. What you attached was not used; send it again after my reply if I should see it."

        /** Under his message, after a question that was asked again ([askOpenQuestionAgain], [answerByText]). */
        const val QUESTION_STILL_OPEN = "I am still waiting for your answer to the question above, so I did not use this message. /stop drops the question."

        /** The turn of a chat he left with /room has a question ([startClarify]). */
        const val QUESTION_IN_THE_APP = "The chat you left has a question for you. Please answer it in the app."

        /** Trailing tick the live edit appends so the user can tell the bot is mid-stream
         *  versus finished. The final edit drops it. */
        const val STREAM_TICK = "▌"

        /** Timer-driven cadence for live edits. 600ms feels close to typing without
         *  tripping Telegram's edit limiter when paired with the gap floor below. */
        /** How long a message may wait in the queue behind another run before the bot gives up on it. */
        const val TURN_START_WAIT_MS: Long = 10L * 60_000L
        const val STREAM_EDIT_INTERVAL_MS: Long = 600L

        /** Hard floor between any two edits to the same placeholder, regardless of why
         *  the edit was triggered (timer or burst). Telegram returns 429 if you go faster. */
        const val STREAM_EDIT_MIN_GAP_MS: Long = 400L

        /** When the rendered text grows by at least this many characters since the last
         *  edit, fire an edit immediately instead of waiting for the next timer tick.
         *  Makes long token bursts feel instant. */
        const val STREAM_EDIT_BURST_THRESHOLD_CHARS: Int = 80

        /** parse_mode value for outbound LLM-generated messages. We render through
         *  TelegramHtmlRenderer first so the body uses Telegram's tiny HTML subset. */
        const val PARSE_MODE_HTML: String = "HTML"

        /** Inline-keyboard prefix for the /doctor "Run fix" buttons. callback_data is
         *  "dfix:<check_id>" where check_id is the DoctorCheck.id (e.g. "db.integrity").
         *  Check ids are short kebab/dot-cased identifiers, comfortably under the 64-byte cap. */
        const val DOCTOR_FIX_CB_PREFIX: String = "dfix:"

    /** Phase 7.7 - confirm/cancel callbacks for the /doctor AutoFix buttons. A bare tap
     *  on `dfix:` now only edits the message to a confirm prompt; only `dfixc:` executes. */
    const val DOCTOR_FIX_CONFIRM_CB_PREFIX: String = "dfixc:"
    const val DOCTOR_FIX_CANCEL_CB_PREFIX: String = "dfixx:"

        // Other inline-keyboard prefixes, registries, and builders live in
        // TelegramKeyboards.kt (approval cards + the two-step /model picker).
        //
        // No approval timeout / auto-deny — the user explicitly asked for "no timeout
        // because the user is busy and might take long to answer". The streaming jobs
        // are torn down between iterations of handleLlmTurn (see the per-iteration
        // typing/edit launch + cancelAndJoin) so a long wait doesn't burn battery or
        // Telegram quota. /stop is still effective via the built-in fast-path.

        /**
         * Process-scoped registry of (toolCallId → (chatId, messageId)) for in-flight
         * approval prompts. Lets the callback handler edit/clean up the right Telegram
         * message when a tap arrives.
         *
         * Soft-capped at MAX_ENTRIES (FIFO of insertion order). Without the cap, a model
         * that produces many never-resolved approval prompts (user away for days) would
         * leak entries until process death. The cap evicts oldest first so any in-flight
         * approval the user might still tap stays addressable.
         */
        object ApprovalPromptRegistry {
            data class Entry(val chatId: Long, val messageId: Long)
            private const val MAX_ENTRIES = 256
            private val byCallId = java.util.concurrent.ConcurrentHashMap<String, Entry>()
            // Tracks insertion order so we know which entry is oldest when we hit the cap.
            // Bounded LinkedHashMap on the same key set would do this for us, but we need
            // concurrent reads, so we pair the concurrent map with a synchronised deque.
            private val insertionOrder = java.util.concurrent.LinkedBlockingDeque<String>()
            fun register(toolCallId: String, chatId: Long, messageId: Long) {
                val wasNew = byCallId.put(toolCallId, Entry(chatId, messageId)) == null
                if (wasNew) {
                    insertionOrder.addLast(toolCallId)
                    // Evict oldest entries while we're over the cap. If pollFirst returns a
                    // key that was already removed from byCallId (e.g. after a clear()), the
                    // remove is a no-op — that's fine, we keep looping until we're under cap.
                    while (byCallId.size > MAX_ENTRIES) {
                        val oldest = insertionOrder.pollFirst() ?: break
                        byCallId.remove(oldest)
                    }
                }
                // If the key was already present, byCallId is updated in-place above. The
                // existing position in insertionOrder is still correct for FIFO eviction
                // (re-registering the same toolCallId re-uses the original slot). No
                // structural change to insertionOrder needed.
            }
            fun get(toolCallId: String): Entry? = byCallId[toolCallId]
            fun clear(toolCallId: String) {
                if (byCallId.remove(toolCallId) != null) {
                    insertionOrder.remove(toolCallId)
                }
            }
            /** Drop every prompt we registered for [chatId]. Called on /new so a reset
             *  conversation doesn't leave stale (toolCallId → messageId) lookups behind. */
            fun clearChat(chatId: Long) {
                val toRemove = byCallId.entries.asSequence()
                    .filter { it.value.chatId == chatId }
                    .map { it.key }
                    .toList()
                for (k in toRemove) {
                    byCallId.remove(k)
                    insertionOrder.remove(k)
                }
            }

            /** Snapshot of every entry whose chatId == [chatId]. Used by /stop and /new
             *  to edit each registered keyboard message in place to "Cancelled" before
             *  clearing the registry — without this the user sees orphan buttons forever. */
            fun snapshotForChat(chatId: Long): List<Pair<String, Entry>> {
                return byCallId.entries.asSequence()
                    .filter { it.value.chatId == chatId }
                    .map { it.key to it.value }
                    .toList()
            }
        }

        /**
         * Process-scoped log of the most recently rejected (non-whitelisted) sender. The
         * foreground notification reads this so a user who enabled the bot with an empty
         * whitelist can DM the bot once, see the rejection in the notification, and copy
         * their chat_id into the whitelist UI. Without this you'd have to dig through
         * logcat to discover your own Telegram chat_id.
         */
        data class RejectedSender(
            val senderId: Long,
            val chatId: Long,
            val atMs: Long,
            /** The name Telegram gives them (first and last name), when it gives one. */
            val name: String? = null,
            /** Their @username without the @, when they have one. */
            val username: String? = null,
        ) {
            /** "Name (@user) · 123", as he reads it before adding anyone. */
            fun label(): String = listOfNotNull(name, username?.let { "@$it" }?.let { if (name != null) "($it)" else it })
                .joinToString(" ")
                .ifEmpty { "?" } + " · $senderId"
        }

        /**
         * The last [KEEP] senders the whitelist turned away, newest first, with the names Telegram
         * gives them. Showing only the newest id, nameless, let a stranger who kept messaging the
         * bot during setup pass for him: whitelisted, a lone entry becomes the owner's chat.
         */
        object RejectedSenderLog {
            const val KEEP = 3
            private val recent = kotlinx.coroutines.flow.MutableStateFlow<List<RejectedSender>>(emptyList())
            val flow: kotlinx.coroutines.flow.StateFlow<List<RejectedSender>> = recent

            fun record(senderId: Long, chatId: Long, name: String? = null, username: String? = null) {
                val entry = RejectedSender(senderId, chatId, System.currentTimeMillis(), name, username)
                recent.update { list -> (listOf(entry) + list.filterNot { it.senderId == senderId }).take(KEEP) }
            }
            fun latest(): RejectedSender? = recent.value.firstOrNull()
            fun recent(): List<RejectedSender> = recent.value
            fun forget(senderId: Long) { recent.update { list -> list.filterNot { it.senderId == senderId } } }
            fun clear() { recent.value = emptyList() }
        }

        /**
         * Process-scoped per-chat ring of recently-handled slash commands. Used to inject
         * "the user just ran /model X" context into the next LLM turn so the model knows
         * what the user did via the app's UI rather than via tool calls. Trims by TTL on
         * read so stale entries vanish without a sweeper.
         */
        object SlashCommandLog {
            private const val MAX_PER_CHAT = 8
            // MutableList values are always accessed under the list's own monitor. CHM
            // provides safe get/putIfAbsent so we can obtain the list atomically; all
            // mutations then go through synchronized(list) so record() and recent() never
            // interleave on the same entry. Using compute() directly was incorrect because
            // it held the CHM bucket lock — not list's monitor — while mutating the list,
            // allowing a concurrent recent() call holding list's monitor to see a
            // partially-updated list.
            private val byChat = java.util.concurrent.ConcurrentHashMap<Long, MutableList<Pair<String, Long>>>()

            fun record(chatId: Long, display: String) {
                val now = System.currentTimeMillis()
                val list = byChat.getOrPut(chatId) { mutableListOf() }
                synchronized(list) {
                    list.add(display to now)
                    while (list.size > MAX_PER_CHAT) list.removeAt(0)
                }
            }

            fun recent(chatId: Long, ttlMs: Long): List<Pair<String, Long>> {
                val list = byChat[chatId] ?: return emptyList()
                val cutoff = System.currentTimeMillis() - ttlMs
                synchronized(list) {
                    list.removeAll { (_, ts) -> ts < cutoff }
                    return list.toList()
                }
            }
        }

        /**
         * The single source of truth for the bot's built-in slash-command menu. Each entry
         * is (command-without-slash, description shown in Telegram's autocomplete menu).
         * Order matches what the user sees when they tap "/" in the chat.
         *
         * Telegram caps each description at 256 chars and the command at 32 chars; keep
         * descriptions short.
         */
        val BUILT_IN_COMMANDS: List<Pair<String, String>> = listOf(
            "start" to "Show a quick welcome and the most useful commands",
            "help" to "List every built-in slash command",
            "new" to "Start a fresh conversation (clears history)",
            "room" to "Talk to one of your rooms here (all its agents answer)",
            "stop" to "Cancel the current generation immediately",
            "status" to "Show service state, current model, assistant, and rate limit",
            "model" to "Show or switch the chat model. Usage: /model [name]",
            "ratelimit" to "Show or set the assistant's max output tokens. Usage: /ratelimit [number|clear]",
            "doctor" to "Run app diagnostics — perms, services, DB, network, Termux",
            "stream" to "Show or toggle auto-streamed screenshots. Usage: /stream [on|off]",
            "screen" to "Send a screenshot of what the phone shows now",
            "runs" to "What is running now: chats and workflows",
            "pause" to "Pause the agent before its next screen action",
            "resume" to "Let a paused agent go on",
            "pending" to "Show again the approvals still waiting for your OK",
        )

        /** Set whenever the service is alive AND its long-poll loop is running. */
        @Volatile var isRunning: Boolean = false
            private set

        fun start(context: Context) {
            val intent = Intent(context, TelegramBotService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, TelegramBotService::class.java))
        }
    }
}

/** True when [conversationId] is one of the owner's locked chats. */
internal fun isLockedChat(conversationId: kotlin.uuid.Uuid, lockedChatIds: List<String>): Boolean =
    conversationId.toString() in lockedChatIds

internal const val LOCKED_CHAT_REPLY =
    "This chat is locked in the app. Unlock it there to continue it here."

/** How a job reaches him on Telegram: the app delivers its answer; the model never sends one. */
internal const val TELEGRAM_JOB_DELIVERY_RULE =
    "For a job that should reach him here, create it with deliver_to='telegram'; the app sends the job's answer to this chat. " +
        "Never call telegram_send_message inside a job."
