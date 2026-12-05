package me.rerere.rikkahub.automation

import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkahub.bootRestoreGate
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.effectiveSource
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.agentrun.AgentRunKind
import me.rerere.rikkahub.data.agentrun.AgentRunRepository
import me.rerere.rikkahub.data.agentrun.AgentRunStatus
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.awaitGenerationTerminal
import kotlin.uuid.Uuid

/**
 * Single dispatch point shared by [ExternalAutomationActivity] (for app-callers via Activity
 * target) and [ExternalAutomationReceiver] (for ADB callers).
 *
 * Two intent actions are recognised:
 *  - `me.rerere.rikkahub.RUN_TASK` — fire-and-forget headless run. The provided prompt
 *    runs against the user's current assistant in a fresh conversation marked headless
 *    (auto-approves tools at fire time, HARDLINE still applies). If the caller provided
 *    `return_action` + `return_package`, the dispatcher posts callback broadcasts:
 *    `accepted` immediately and a terminal `completed` / `failed` / `cancelled` /
 *    `blocked` / `rejected` broadcast when the run finishes.
 *  - `me.rerere.rikkahub.RUN_JOB` — fires an existing scheduled job (`job_id`) through its own
 *    run, so the approvals he pinned on it apply. A free-text RUN_TASK never gets pins.
 *  - `me.rerere.rikkahub.RUN_CHAT` — interactive. The activity opens the quick-ask
 *    dialog with the prompt pre-filled; the user reviews and presses send (RUN_CHAT
 *    never auto-sends).
 *
 * Trust model ([classifyTrust]):
 *  1. If `enabled` flag is OFF → reject every call with `rejected:disabled`.
 *  2. If the caller's package is verified and in `trustedPackages` → run. Android only
 *     reveals the launching package when that app opts in (or uses startActivityForResult);
 *     Tasker and MacroDroid do neither, so this rarely matches them.
 *  3. If the `token` extra equals the owner's token (Local tools page) → run. This is how
 *     Tasker, MacroDroid and adb callers are recognised.
 *  4. Otherwise → rejected with `rejected:untrusted_caller` on both the activity and the
 *     receiver path (there is no per-call dialog).
 *
 * Extras keys (case-sensitive, matching spec):
 *   - `task` (string) or `task_b64` (Base64-NO_WRAP) — the prompt for RUN_TASK
 *   - `chat` (string) or `chat_b64` — the prompt for RUN_CHAT
 *   - `request_id` (string) — caller correlation id, echoed in callback
 *   - `return_action` (string) — broadcast action for callback
 *   - `return_package` (string) — package to deliver callback to
 *   - `token` (string) — the owner's caller token, see trust model step 3
 *
 * Result codes (in callback broadcast `extra("status", String)`):
 *   - `accepted` — handed off to ChatService
 *   - `completed` — generation finished without error
 *   - `failed` — generation threw or returned an error message
 *   - `cancelled` — user cancelled mid-run
 *   - `blocked` — the safety floor (HARDLINE) or the unattended rule refused a tool call inside
 *     the headless run; `message` names the tools ([externalRunEnd])
 *   - `rejected` — caller failed the trust gate
 */
class ExternalAutomationDispatcher(
    private val context: Context,
    private val config: ExternalAutomationConfig,
    private val chatService: ChatService,
    private val conversationRepo: ConversationRepository,
    private val settingsStore: SettingsStore,
    private val appScope: AppScope,
    /**
     * Phase 24 — unified AgentRun ledger writer. Every external-automation RUN_TASK is an
     * autonomous run that survives only as long as the process: writing it to the ledger
     * means a kill mid-run is reconciled to `process_lost` on next start. No DI-cycle risk.
     */
    private val agentRunRepo: AgentRunRepository,
    /** RUN_JOB: fires an existing scheduled job by id, with its pins (see [ExternalJobRunner]). */
    private val jobRunner: ExternalJobRunner,
) {

    sealed class TrustResult {
        data object Trusted : TrustResult()
        data object PendingUserApproval : TrustResult()
        data object Disabled : TrustResult()
    }

    suspend fun classifyCaller(callerPackage: String?, presentedToken: String? = null): TrustResult =
        classifyTrust(
            enabled = config.isEnabled(),
            callerPackage = callerPackage,
            trustedPackages = config.trustedPackages(),
            storedToken = config.token(),
            presentedToken = presentedToken,
        )

    /**
     * Dispatch a RUN_TASK intent. Pre-condition: caller is trusted (or user just approved
     * via the activity dialog). Logs the invocation, kicks off the generation in a
     * background coroutine, and posts callback broadcasts if [returnAction]/[returnPackage]
     * were provided.
     *
     * Returns a stable status string the caller can show / log immediately. The actual
     * generation runs async and produces its terminal status via the callback path.
     */
    suspend fun dispatchTask(
        prompt: String,
        callerPackage: String,
        requestId: String?,
        returnAction: String?,
        returnPackage: String?,
    ): String {
        val parsedPrompt = prompt.trim()
        if (parsedPrompt.isEmpty()) {
            log(callerPackage, "RUN_TASK", "rejected:empty_prompt", requestId)
            sendCallback(returnAction, returnPackage, requestId, "rejected", "empty prompt")
            return "rejected:empty_prompt"
        }

        // Dedup: Tasker / MacroDroid retries can re-fire the same intent multiple times in
        // quick succession (e.g. on display-on triggers that fire twice during the wake
        // settle). Without this, every retry would spawn a fresh conversation + LLM run.
        // Keyed by (callerPackage, requestId) — a blank requestId opts out of dedup since
        // the caller did not tag the invocation. Window is conservative (60 s) and entries
        // are pruned lazily on every dispatchTask call.
        if (!requestId.isNullOrBlank()) {
            val dedupKey = callerPackage + "\u0000" + requestId
            val nowMs = android.os.SystemClock.elapsedRealtime()
            pruneRecentRequestIds(nowMs)
            val seenAt = recentRequestIds[dedupKey]
            if (seenAt != null && nowMs - seenAt < REQUEST_ID_DEDUP_WINDOW_MS) {
                log(callerPackage, "RUN_TASK", "deduped:request_id_replay", requestId)
                sendCallback(returnAction, returnPackage, requestId, "rejected", "duplicate request_id within ${REQUEST_ID_DEDUP_WINDOW_MS / 1000}s window")
                return "rejected:duplicate_request_id"
            }
            recentRequestIds[dedupKey] = nowMs
        }

        sendCallback(returnAction, returnPackage, requestId, "accepted", null)
        log(callerPackage, "RUN_TASK", "accepted", requestId)

        // As foreground WorkManager work, so the process lives until the run ends (see the worker).
        val queued = parsedPrompt.length <= ExternalAutomationWorker.MAX_PROMPT_CHARS && runCatching {
            ExternalAutomationWorker.enqueue(context, parsedPrompt, requestId, returnAction, returnPackage)
        }.onFailure { Log.w(TAG, "external task could not be queued; running it in-process", it) }.isSuccess
        if (!queued) {
            appScope.launch(Dispatchers.IO) {
                runHeadless(parsedPrompt, requestId, returnAction, returnPackage)
            }
        }

        return "accepted"
    }

    internal suspend fun runHeadless(
        prompt: String,
        requestId: String?,
        returnAction: String?,
        returnPackage: String?,
    ) {
        // Fresh-process entry: wait for a staged restore install before
        // resolving the assistant out of the restored settings store.
        bootRestoreGate.await()
        val assistant = withContext(Dispatchers.IO) {
            settingsStore.settingsFlowRaw.first().getCurrentAssistant()
        }
        val conv = Conversation.ofId(
            id = Uuid.random(),
            assistantId = assistant.id,
            newConversation = true,
        ).copy(title = "[External] ${prompt.take(40).ifBlank { "(empty)" }}")
        conversationRepo.insertConversation(conv)
        chatService.initializeConversation(conv.id)
        HeadlessConversations.mark(conv.id)
        // Phase 24 — open the cross-pillar ledger row. domain_id is the caller's request_id
        // when supplied (lets the ledger correlate to the caller's own logs); otherwise the
        // conversation id, which is always unique. Best-effort — never breaks the run.
        val ledgerId = agentRunRepo.open(
            kind = AgentRunKind.ExternalAutomation,
            domainId = requestId?.takeIf { it.isNotBlank() } ?: conv.id.toString(),
            metadata = buildJsonObject {
                put("conversation_id", conv.id.toString())
                if (!requestId.isNullOrBlank()) put("request_id", requestId)
            },
        )
        try {
            chatService.sendMessage(
                conv.id,
                listOf(UIMessagePart.Text(prompt)),
                appOrigin = me.rerere.rikkahub.service.AppOrigin.AUTOMATION,
            )
            // The naive `withTimeoutOrNull { …first { it == null } }` + null-check is broken:
            // a true timeout AND a successful completion both return null, so every finished
            // run was misclassified as a timeout (failed). awaitGenerationTerminal uses a Unit
            // sentinel to distinguish them (shared with CronJobWorker / SubAgentEngine).
            val completed = awaitGenerationTerminal(
                chatService.getGenerationJobStateFlow(conv.id),
                15L * 60_000L,
            )
            if (!completed) {
                // Mirror finishRunLlm: stop the generation the caller was just
                // told failed, or it keeps burning tokens in a conversation nobody watches
                // (the other three awaitGenerationTerminal callers all stop).
                runCatching { chatService.stopGeneration(conv.id) }
                    .onFailure { Log.w(TAG, "stopGeneration after timeout failed", it) }
                agentRunRepo.markTerminal(ledgerId, AgentRunStatus.failed, "exceeded 15-minute generation cap")
                sendCallback(returnAction, returnPackage, requestId, "failed", "exceeded 15-minute generation cap")
            } else {
                // "the job cleared" is not "the turn finished": a user
                // Stop (chat button, QS Stop-agent tile, thermal pause) clears the job too, and
                // this path used to report "completed" + succeeded for work that was aborted.
                // Its siblings read the stop marker (CronJobWorker.classifyStoppedLlmRun,
                // SubAgentEngine.isCancelledTurn); this one now does the same.
                // A run whose tools the safety floor or the unattended rule refused reports
                // "blocked" (it used to say "completed").
                val messages = runCatching {
                    chatService.peekConversationState(conv.id)
                        ?: conversationRepo.getConversationById(conv.id)
                }.onFailure { Log.w(TAG, "stop-marker read failed for ${conv.id}", it) }
                    .getOrNull()
                    ?.currentMessages
                    .orEmpty()
                val (end, detail) = externalRunEnd(messages)
                when (end) {
                    ExternalRunEnd.CANCELLED -> agentRunRepo.markTerminal(ledgerId, AgentRunStatus.cancelled, detail)
                    ExternalRunEnd.BLOCKED -> agentRunRepo.markTerminal(ledgerId, AgentRunStatus.failed, detail)
                    ExternalRunEnd.COMPLETED -> agentRunRepo.markTerminal(ledgerId, AgentRunStatus.succeeded)
                }
                sendCallback(returnAction, returnPackage, requestId, end.wire, detail)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "external automation run failed", t)
            val terminal = if (t is kotlinx.coroutines.CancellationException) {
                AgentRunStatus.cancelled
            } else {
                AgentRunStatus.failed
            }
            agentRunRepo.markTerminal(ledgerId, terminal, "${t::class.simpleName}: ${t.message.orEmpty()}")
            sendCallback(returnAction, returnPackage, requestId, "failed", "${t::class.simpleName}: ${t.message.orEmpty()}")
        } finally {
            HeadlessConversations.unmark(conv.id)
        }
    }

    /**
     * Convenience for the receiver path that already has classified rejection status.
     *
     * Full-protocol round - [callerTrusted] gates the callback broadcast: on the
     * disabled/untrusted paths the caller is unknown, and broadcasting a caller-chosen
     * action/package with this app's identity was a confused-deputy beacon any app
     * could trigger via the exported receiver. Only rejections of already-trusted
     * callers get a callback.
     */
    /**
     * RUN_CHAT ack: RUN_CHAT was advertised in the manifest while every
     * call terminated as not_implemented. The UI launch itself belongs to the activity
     * (context-scoped); this logs the call and fires the caller's accepted callback.
     */
    suspend fun acceptChatPrefill(
        callerPackage: String,
        requestId: String?,
        returnAction: String?,
        returnPackage: String?,
    ): String {
        log(callerPackage, "RUN_CHAT", "accepted", requestId)
        sendCallback(returnAction, returnPackage, requestId, "accepted", null)
        return "accepted"
    }

    /**
     * RUN_JOB: fire the scheduled job [jobId] as it is, through its own run, so its pinned
     * approvals apply. It needs his token ([presentedToken]) even from a trusted package: it
     * fires pinned power. Answers "accepted" or "rejected:<reason>" (callback too).
     */
    suspend fun dispatchJob(
        jobId: String?,
        presentedToken: String?,
        callerPackage: String,
        requestId: String?,
        returnAction: String?,
        returnPackage: String?,
    ): String {
        val status = if (!runJobTokenPresented(config.token(), presentedToken)) {
            "rejected:token_required"
        } else {
            jobRunner.run(jobId)
        }
        log(callerPackage, "RUN_JOB", status, requestId)
        if (status == "accepted") {
            sendCallback(returnAction, returnPackage, requestId, "accepted", null)
        } else {
            sendCallback(returnAction, returnPackage, requestId, "rejected", status.removePrefix("rejected:"))
        }
        return status
    }

    suspend fun rejectAndCallback(
        callerPackage: String,
        action: String,
        requestId: String?,
        returnAction: String?,
        returnPackage: String?,
        reason: String,
        callerTrusted: Boolean = false,
    ) {
        log(callerPackage, action, "rejected:$reason", requestId)
        if (callerTrusted) {
            sendCallback(returnAction, returnPackage, requestId, "rejected", reason)
        }
    }

    private fun sendCallback(
        returnAction: String?,
        returnPackage: String?,
        requestId: String?,
        status: String,
        message: String?,
    ) {
        if (returnAction.isNullOrBlank() || returnPackage.isNullOrBlank()) return
        val intent = Intent(returnAction).apply {
            setPackage(returnPackage)
            putExtra(EXTRA_STATUS, status)
            putExtra(EXTRA_REQUEST_ID, requestId.orEmpty())
            if (!message.isNullOrBlank()) putExtra(EXTRA_MESSAGE, message)
            // FLAG_INCLUDE_STOPPED_PACKAGES so the callback reaches Tasker even when it's
            // currently background-frozen (Tasker has the manifest-receiver path enabled,
            // but stopped-package state can still drop the broadcast otherwise).
            addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
        }
        runCatching { context.sendBroadcast(intent) }.onFailure {
            Log.w(TAG, "callback broadcast failed", it)
        }
    }

    private suspend fun log(
        callerPackage: String,
        action: String,
        status: String,
        requestId: String?,
    ) {
        config.logInvocation(
            ExternalAutomationConfig.InvocationLog(
                timestampMs = System.currentTimeMillis(),
                callerPackage = callerPackage,
                action = action,
                status = status,
                requestId = requestId,
            )
        )
    }

    // ---- Request-id dedup state ----

    private val recentRequestIds = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** Drop dedup entries older than the window. Called on every dispatchTask so a
     *  one-shot caller doesn't leave entries piling up forever. */
    private fun pruneRecentRequestIds(nowMs: Long) {
        if (recentRequestIds.isEmpty()) return
        val cutoff = nowMs - REQUEST_ID_DEDUP_WINDOW_MS
        val it = recentRequestIds.entries.iterator()
        while (it.hasNext()) {
            if (it.next().value < cutoff) it.remove()
        }
    }

    companion object {
        const val ACTION_RUN_TASK = "me.rerere.rikkahub.RUN_TASK"
        const val ACTION_RUN_CHAT = "me.rerere.rikkahub.RUN_CHAT"
        /** Fires an existing scheduled job by [EXTRA_JOB_ID], with its pinned approvals. */
        const val ACTION_RUN_JOB = "me.rerere.rikkahub.RUN_JOB"
        const val EXTRA_JOB_ID = "job_id"
        private const val REQUEST_ID_DEDUP_WINDOW_MS = 60_000L
        const val EXTRA_TASK = "task"
        const val EXTRA_TASK_B64 = "task_b64"
        const val EXTRA_CHAT = "chat"
        const val EXTRA_CHAT_B64 = "chat_b64"
        const val EXTRA_REQUEST_ID = "request_id"
        const val EXTRA_RETURN_ACTION = "return_action"
        const val EXTRA_RETURN_PACKAGE = "return_package"
        /** The caller token from [ExternalAutomationConfig.tokenFlow]. */
        const val EXTRA_TOKEN = "token"
        const val EXTRA_STATUS = "status"
        const val EXTRA_MESSAGE = "message"

        private const val TAG = "ExtAutomation"

        /**
         * Pull the prompt out of an intent. Spec mandates support for both raw string and
         * Base64-NO_WRAP encoded forms (Tasker has historically corrupted unicode strings,
         * so the b64 form is the safe path).
         */
        fun extractPrompt(intent: Intent, rawKey: String, b64Key: String): String? =
            extractPromptStrings(
                raw = intent.getStringExtra(rawKey),
                base64Encoded = intent.getStringExtra(b64Key),
            )

        /**
         * Pure-logic version of [extractPrompt] taking the two string values directly. Lets
         * us unit-test the precedence + base64-decode logic on the JVM without an Intent.
         * Public-internal so the extractor stays a single source of truth across the
         * Activity, Receiver, and tests.
         */
        @JvmStatic
        fun extractPromptStrings(raw: String?, base64Encoded: String?): String? {
            raw?.takeIf { it.isNotBlank() }?.let { return it }
            base64Encoded?.takeIf { it.isNotBlank() }?.let { encoded ->
                return runCatching {
                    String(java.util.Base64.getUrlDecoder().decode(encoded))
                }.recoverCatching {
                    String(java.util.Base64.getDecoder().decode(encoded))
                }.getOrNull()
            }
            return null
        }
    }
}

/**
 * The trust gate for an incoming automation call: off means [ExternalAutomationDispatcher.TrustResult.Disabled];
 * a verified package on the trusted list, or a [presentedToken] equal to the [storedToken]
 * (constant-time compare; no token set matches nothing), is trusted; anything else is not.
 */
internal fun classifyTrust(
    enabled: Boolean,
    callerPackage: String?,
    trustedPackages: Set<String>,
    storedToken: String?,
    presentedToken: String?,
): ExternalAutomationDispatcher.TrustResult {
    if (!enabled) return ExternalAutomationDispatcher.TrustResult.Disabled
    if (!callerPackage.isNullOrBlank() && callerPackage in trustedPackages) {
        return ExternalAutomationDispatcher.TrustResult.Trusted
    }
    if (!storedToken.isNullOrEmpty() && !presentedToken.isNullOrEmpty() &&
        java.security.MessageDigest.isEqual(storedToken.toByteArray(), presentedToken.toByteArray())
    ) {
        return ExternalAutomationDispatcher.TrustResult.Trusted
    }
    return ExternalAutomationDispatcher.TrustResult.PendingUserApproval
}

/**
 * RUN_JOB's own check: the caller presented his token (constant-time compare; no token set
 * matches nothing). A trusted package alone is not enough for pinned power.
 */
internal fun runJobTokenPresented(storedToken: String?, presentedToken: String?): Boolean =
    !storedToken.isNullOrEmpty() && !presentedToken.isNullOrEmpty() &&
        java.security.MessageDigest.isEqual(storedToken.toByteArray(), presentedToken.toByteArray())

/** How a finished RUN_TASK ends, with the `status` its callback carries. */
internal enum class ExternalRunEnd(val wire: String) { COMPLETED("completed"), CANCELLED("cancelled"), BLOCKED("blocked") }

/**
 * The terminal callback for a run that reached its end: [ExternalRunEnd.CANCELLED] when its last
 * reply was stopped, [ExternalRunEnd.BLOCKED] when the safety floor or the unattended rule refused
 * any of its tools (the message names them), otherwise [ExternalRunEnd.COMPLETED]. A tool he
 * declined himself is a normal answer, not a block.
 */
internal fun externalRunEnd(messages: List<me.rerere.ai.ui.UIMessage>): Pair<ExternalRunEnd, String?> {
    val stopReason = messages.lastOrNull { it.role == me.rerere.ai.core.MessageRole.ASSISTANT }?.stopReason
    if (stopReason == me.rerere.rikkahub.data.ai.STOP_REASON_CANCELLED) return ExternalRunEnd.CANCELLED to "cancelled"
    val blocked = messages.flatMap { it.parts }
        .filterIsInstance<UIMessagePart.Tool>()
        .filter { tool ->
            val state = tool.approvalState as? me.rerere.ai.ui.ToolApprovalState.Denied ?: return@filter false
            val source = state.effectiveSource
            source == me.rerere.ai.ui.DenialSource.SAFETY_FLOOR || source == me.rerere.ai.ui.DenialSource.UNATTENDED ||
                source == me.rerere.ai.ui.DenialSource.NOT_PRESENT
        }
        .map { it.toolName }
        .distinct()
    if (blocked.isNotEmpty()) return ExternalRunEnd.BLOCKED to "blocked: ${blocked.joinToString()}"
    return ExternalRunEnd.COMPLETED to null
}
