package me.rerere.rikkahub.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.RemoteInput
import androidx.core.content.edit
import me.rerere.rikkahub.bootRestoreGate
import me.rerere.rikkahub.R
import me.rerere.rikkahub.utils.NotificationProgressSpec
import me.rerere.rikkahub.utils.cancelNotification
import me.rerere.rikkahub.utils.sendNotification
import java.time.Instant
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.brief.DailyBriefJob
import me.rerere.rikkahub.data.agentrun.AgentRunKind
import me.rerere.rikkahub.data.agentrun.AgentRunRepository
import me.rerere.rikkahub.data.agentrun.AgentRunStatus
import me.rerere.rikkahub.data.ai.STOP_REASON_CANCELLED
import me.rerere.rikkahub.data.ai.isCancelledTurn
import me.rerere.rikkahub.data.ai.limits.TurnBudget
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import me.rerere.rikkahub.data.ai.tools.LocalTools
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.findAssistantById
import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity
import me.rerere.rikkahub.data.db.entity.ScheduledJobRunEntity
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.ScheduledJobRepository
import me.rerere.rikkahub.data.repository.ScheduledJobRunRepository
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

private const val TAG = "CronJobWorker"

/**
 * Outer bound on how long after [startedAtMs] a WorkManager replay can plausibly arrive.
 * Since 10-BG-06 this window only applies to CATCHUP fires; a natural fire whose slot
 * already has a terminal non-skip row is suppressed regardless of age.
 */
internal const val REPLAY_WINDOW_MS = 10L * 60_000L

/** Run outcomes that never consume their slot: a later fire of the same slot is not a replay. */
private val REPLAY_EXEMPT_OUTCOMES =
    setOf("concurrent_skip", "skipped_catchup", "skipped_quiet", "skipped_paused", "skipped_cap", "cancelled")

/**
 * How long a natural fire that failed on the provider or the network waits for its one retry.
 * Longer than [REPLAY_WINDOW_MS], so the replay guard never mistakes the retry for a replay.
 */
internal const val CRON_RETRY_DELAY_MS = 15L * 60_000L

/** Failed slots in a row after which a recurring job pauses itself and says why, once. */
internal const val CRON_AUTO_PAUSE_AFTER = 3

/** Per-job time of the last self-pause; the failure streak restarts after it. */
private const val AUTO_PAUSE_PREFS = "cron_auto_pause"

/** Failure kinds a short wait can fix: the provider or the network, not the job itself. */
private val RETRYABLE_FAILURE_KINDS =
    setOf(ChatErrorKind.NETWORK, ChatErrorKind.SERVER, ChatErrorKind.RATE_LIMIT, ChatErrorKind.TIMEOUT)

internal fun isRetryableFailureKind(kind: ChatErrorKind?): Boolean = kind in RETRYABLE_FAILURE_KINDS

/** Run outcomes that are a run going wrong. */
private val FAILED_RUN_OUTCOMES = setOf("failed", "timed_out")

/** Run outcomes that say nothing about a job's health: skipped slots, replays, user stops. */
private val HEALTH_NEUTRAL_OUTCOMES = setOf(
    "concurrent_skip", "skipped_catchup", "skipped_quiet", "skipped_paused", "skipped_cap",
    "skipped_daily_cap", "process_killed_replay", "cancelled",
)

/**
 * Whether a failed fire earns its one delayed retry: a natural fire of a recurring job (not a
 * manual run, not already a retry) whose failure was transient and ran no tool, so the retry
 * cannot repeat a side effect.
 */
internal fun shouldRetryFailedFire(
    outcome: String,
    retryable: Boolean,
    scheduleType: String,
    isManual: Boolean,
    isRetry: Boolean,
): Boolean = outcome in FAILED_RUN_OUTCOMES && retryable && scheduleType == "cron" && !isManual && !isRetry

/**
 * Failed slots in a row, newest first, from the job's run history. A retry shares its fire's
 * slot, so a fire and its retry count once; skips and user stops neither count nor break it.
 * Runs that started at or before [sinceMs] (the job's last self-pause) never count, so a job the
 * owner turns back on gets a fresh streak instead of pausing again on its first failure.
 */
internal fun consecutiveFailedSlots(recentNewestFirst: List<ScheduledJobRunEntity>, sinceMs: Long = 0L): Int =
    recentNewestFirst.asSequence()
        .filter { it.startedAtMs > sinceMs }
        .filterNot { it.outcome in HEALTH_NEUTRAL_OUTCOMES }
        .takeWhile { it.outcome in FAILED_RUN_OUTCOMES }
        .map { it.scheduledAtMs }
        .distinct()
        .count()

/** True when any tool of the run started (or answered): retrying it could repeat a side effect. */
internal fun anyToolStarted(messages: List<me.rerere.ai.ui.UIMessage>): Boolean =
    messages.any { message ->
        message.parts.any { it is UIMessagePart.Tool && (it.executionStartedAt != null || it.isExecuted) }
    }

/**
 * Whether an LLM run that timed out earns the one delayed retry (see [shouldRetryFailedFire]).
 * A run that started no tool always does. A run that started one does not, since a retry could
 * repeat its side effect - except the Daily brief, whose tools (calendar, weather, list_jobs, job
 * history, memory search) only read, so running it again repeats nothing. That is checked, not
 * assumed: every tool it started must be a pure read by policy, so a brief that also posted a
 * notification (or any job tagged `brief` that writes) keeps the old rule. The brief always
 * starts tools, so a slow morning used to lose the day's brief. Null [messages] (the chat could
 * not be read) is never retried.
 */
internal fun timedOutRunRetryable(isBrief: Boolean, messages: List<me.rerere.ai.ui.UIMessage>?): Boolean {
    if (messages == null) return false
    val started = messages.flatMap { it.parts }
        .filterIsInstance<UIMessagePart.Tool>()
        .filter { it.executionStartedAt != null || it.isExecuted }
    return started.isEmpty() ||
        (isBrief && started.all { me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults.isParallelSafeByPolicy(it.toolName) })
}

/**
 * The messages this run added: [all] minus those already in the chat before it ([before]). The
 * Daily brief writes every morning into the same chat, where the owner also replies; judging the
 * whole chat let one earlier memory save or notification block every later brief's retry.
 * Null [all] (unreadable) stays null.
 */
internal fun messagesOfThisRun(all: List<me.rerere.ai.ui.UIMessage>?, before: Set<Uuid>): List<me.rerere.ai.ui.UIMessage>? =
    all?.filter { it.id !in before }

/**
 * The thinking cap for a scheduled run, applied to that run only: the Daily brief thinks at low
 * effort. At the assistant's own (max) effort it took 7.7 minutes one day and ran past the
 * 9-minute wait the next. Other jobs keep the assistant's level.
 */
internal fun cronReasoningCap(job: ScheduledJobEntity): me.rerere.ai.core.ReasoningLevel? =
    if (isDailyBriefJob(job)) me.rerere.ai.core.ReasoningLevel.LOW else null

/**
 * Prepended to every cron LLM-mode prompt. Models otherwise treat a `post_notification`
 * call as "done" and leave a terse chat reply, but the reply IS what the user reads when
 * they tap that notification (it deep-links back to this conversation), so it has to
 * carry the full result, not the notification.
 */
/** WorkManager stops a non-foreground CoroutineWorker at ~10 min. The old
 * 15-minute wait could never finish: the worker was cancelled first and the run row stayed
 * "running" until boot recovery. Stay under the ceiling and record an honest timeout, which
 * also stops the generation.
 *
 * The effective wait is now [TurnBudget.cronLlmWaitMs]: the whole turn budget when the worker
 * runs as a foreground service (BackgroundRunForeground.promote), min(user turn budget, this
 * ceiling) when Android refused that, so a job can never wait past the turn's own cap. */
internal const val CRON_LLM_TIMEOUT_MS = 9L * 60_000L

internal const val CRON_DELIVERY_DIRECTIVE = "[System] Your full text reply to this task is saved to a conversation the user can open in the app, including by tapping any notification you post (the notification deep-links to this conversation). ALWAYS write your complete result as your reply here. If you also call post_notification, keep the notification a short alert and still include the full content in your reply. Do not rely on writing files or external channels for the user to read the result: your reply in this conversation is the record."

private const val PREVIOUS_DELIVERY_CHARS = 1_500

/**
 * What the run is told about its own last delivery, so a daily brief can skip what it already
 * reported instead of repeating yesterday. Citation markers are dropped and the excerpt is
 * capped; null when the last reply is empty.
 */
internal fun previousDeliveryNote(reply: String, deliveredAtMs: Long, zone: java.time.ZoneId = java.time.ZoneId.systemDefault()): String? {
    val clean = me.rerere.rikkahub.ui.components.message.cleanSpokenText(reply).trim()
    if (clean.isEmpty()) return null
    val excerpt = if (clean.length <= PREVIOUS_DELIVERY_CHARS) {
        clean
    } else {
        clean.take(PREVIOUS_DELIVERY_CHARS).substringBeforeLast(' ') + " …"
    }
    val date = java.time.format.DateTimeFormatter.ofPattern("EEE d MMM, HH:mm", java.util.Locale.ENGLISH)
        .format(Instant.ofEpochMilli(deliveredAtMs).atZone(zone))
    return "$PREVIOUS_DELIVERY_HEAD ($date):\n<<<\n$excerpt\n>>>\n$PREVIOUS_DELIVERY_TAIL"
}

private const val PREVIOUS_DELIVERY_HEAD = "[System] For reference, your previous delivery for this task"
private const val PREVIOUS_DELIVERY_TAIL =
    "Do this run's task in full, but do not repeat items already reported there unless there is a real update."

/** The prompt text with a [previousDeliveryNote] cut out (it is machinery, like the directive). */
internal fun withoutPreviousDeliveryNote(text: String): String {
    val start = text.indexOf(PREVIOUS_DELIVERY_HEAD)
    if (start < 0) return text
    val end = text.indexOf(PREVIOUS_DELIVERY_TAIL, start)
    if (end < 0) return text
    return (text.substring(0, start) + text.substring(end + PREVIOUS_DELIVERY_TAIL.length)).trim()
}

/**
 * Wait for the ChatService generation job on [flow] to terminate (transition to null)
 * within a wall-clock [timeoutMs] cap. Returns `true` on natural completion, `false` if
 * the cap fired first.
 *
 * The `Unit` sentinel is load-bearing: `.first { it == null }` returns the matched value
 * (null), and `withTimeoutOrNull` also returns null on timeout. Without the sentinel the
 * two outcomes are indistinguishable — every successful LLM-mode cron run was
 * misclassified as `timed_out` until this fix. (SubAgentEngine carries the same fix
 * inline; this helper exists so a JVM unit test can pin the contract.)
 */
internal suspend fun awaitGenerationTerminal(
    flow: Flow<Job?>,
    timeoutMs: Long,
): Boolean {
    val completed: Unit? = withTimeoutOrNull(timeoutMs) {
        flow.first { it == null }
        Unit
    }
    return completed != null
}

/** How long a cron run's message may wait in the chat's queue before the run counts as not started. */
internal const val CRON_TURN_START_WAIT_MS = 30_000L

internal const val CRON_RUN_NOT_STARTED =
    "the chat was waiting on an earlier approval or a paused queue; this run did not start"

internal const val CRON_RUN_CHAT_BUSY = "the chat was busy with another reply; this run did not start"

/** Why a run's turn never started, as its run row says it, and whether a later try may get in. */
internal data class CronNotStarted(val note: String, val retryable: Boolean)

/**
 * A reply still running in the chat ([generating]) with the queue not paused: the chat was busy,
 * and the run's one retry may find it free. Otherwise a parked approval or a paused queue held
 * the run, and only he can clear that.
 */
internal fun cronNotStarted(generating: Boolean, queue: MessageQueueState?): CronNotStarted =
    if (generating && queue?.paused != true) {
        CronNotStarted(CRON_RUN_CHAT_BUSY, retryable = true)
    } else {
        CronNotStarted(CRON_RUN_NOT_STARTED, retryable = false)
    }

internal enum class OwnTurnWait { NOT_STARTED, TIMED_OUT, FINISHED }

/**
 * Waits for the run's own turn ([t]): its message must leave the queue within [startWaitMs] and
 * its turn end within [finishWaitMs]. A message that was dropped or never saved (it did not land
 * in the chat) did not start either. "The chat's job is gone" is not enough: a message queued behind a
 * parked approval or a paused queue has no job, and the run was recorded as a success.
 */
internal suspend fun awaitOwnTurn(t: TurnTicket, startWaitMs: Long, finishWaitMs: Long): OwnTurnWait =
    awaitOwnTurn(t, startWaitMs) { finishWaitMs }

/** As above, with the finish wait worked out once the turn started (see [cronFinishWaitMs]). */
internal suspend fun awaitOwnTurn(t: TurnTicket, startWaitMs: Long, finishWaitMs: () -> Long): OwnTurnWait {
    if (withTimeoutOrNull(startWaitMs) { t.started.await() } == null) return OwnTurnWait.NOT_STARTED
    if (withTimeoutOrNull(finishWaitMs()) { t.finished.await() } == null) return OwnTurnWait.TIMED_OUT
    // The id is set before the save: a turn cancelled during the save wrote nothing.
    return if (t.saved.isCompleted) OwnTurnWait.FINISHED else OwnTurnWait.NOT_STARTED
}

/**
 * How long a run waits for its started turn to end ([waitMs]: [TurnBudget.cronLlmWaitMs]). A
 * promoted run also waits out a forced stop's wrap-up, which may run [WRAP_UP_BUDGET_MS] past the
 * turn's own limit: cut there, a finished turn was stopped and recorded timed_out. A run not
 * promoted keeps the time it already waited for the turn to start ([startWaitedMs]) inside
 * WorkManager's ceiling as well: the 30 s start wait plus a 9 min finish wait left it about 30 s
 * from the ~10 min stop.
 */
internal fun cronFinishWaitMs(waitMs: Long, promoted: Boolean, startWaitedMs: Long = 0L): Long =
    if (promoted) {
        waitMs + me.rerere.rikkahub.data.ai.WRAP_UP_BUDGET_MS
    } else {
        minOf(waitMs, TurnBudget.CRON_WORKER_CEILING_MS - startWaitedMs).coerceAtLeast(0L)
    }

/**
 * Whether the Daily brief may write into its last chat: no tool there waits for his answer, and
 * the chat's queue is not paused with messages in it. Either way the brief would wait behind
 * them and never run; it starts a new chat instead. Kept messages (held for his Resume) don't
 * count: the queue passes over them, so the brief would not wait behind them.
 */
internal fun briefChatReusable(conv: Conversation, queueState: MessageQueueState?): Boolean {
    val parked = conv.currentMessages.any { message -> message.parts.any { it is UIMessagePart.Tool && it.isPending } }
    if (parked) return false
    return !(queueState != null && queueState.paused && queueState.messages.any { !it.restored })
}

/**
 * The Daily brief's last chat [id] as it is now, or null when it is gone: deleted, even with a
 * session left over from the delete (the brief went into it, its saves were refused, and the
 * day's brief was lost while the run reported success), or no longer saved.
 */
internal suspend fun briefChatNow(
    chatService: ChatService,
    repo: ConversationRepository,
    id: Uuid,
): Conversation? {
    if (!repo.existsConversationById(id) || chatService.deletedConversations.isDeleted(id)) return null
    // The live chat when it is open: the row can lag behind a tool that just parked.
    val live = chatService.peekConversationState(id)?.takeIf { it.messageNodes.isNotEmpty() }
    return live ?: repo.getConversationById(id)
}

/**
 * Turn an [awaitGenerationTerminal] result into the LLM-mode run outcome, stopping the
 * still-running generation on timeout via [stop]. Left uncalled, a timed-out generation
 * keeps burning tokens indefinitely, and a later fire of the same job can start a second
 * parallel generation while the first is still going. [stop] is responsible for its own
 * failure handling (see the call site in [CronJobWorker.runLlm]) — this function only
 * guarantees it is invoked before the timeout is reported. Split out (like
 * [awaitGenerationTerminal]) so a JVM test can pin the stop-on-timeout contract without a
 * live ChatService.
 */
internal suspend fun finishRunLlm(
    completed: Boolean,
    convId: Uuid,
    /** How long the run waited for its turn. */
    waitMs: Long = TurnBudget.cronLlmWaitMs(),
    stop: suspend () -> Unit,
): Triple<String, String?, Uuid?> {
    if (!completed) {
        stop()
        return Triple("timed_out", "llm turn exceeded ${waitMs / 60_000}min", convId)
    }
    return Triple("success", null, convId)
}

/**
 * Classify a completed LLM-mode turn by the stop marker
 * GenerationLoop stamped on its final assistant message.
 *
 * A user-stopped turn is stamped [STOP_REASON_CANCELLED] (P0.5.1) and must NOT be recorded
 * as a successful job run or announced with a success notification: the work was
 * interrupted. Other forced stops (loop guard / max steps / tool errors) keep the historic
 * behavior - the run is recorded as success with a "stopped early" note, because the turn
 * did complete and the note is the honest qualifier.
 *
 * Returns null when the turn ended naturally (caller keeps the plain result).
 */
internal data class StoppedLlmRunOutcome(val status: String, val note: String)

internal fun classifyStoppedLlmRun(completed: Boolean, stopNote: String?): StoppedLlmRunOutcome? = when {
    !completed || stopNote == null -> null
    isCancelledTurn(stopNote) -> StoppedLlmRunOutcome("cancelled", "stopped early: $STOP_REASON_CANCELLED")
    else -> StoppedLlmRunOutcome("success", "stopped early: $stopNote")
}

/**
 * Brief round - the Daily brief is recognized by its stable id (or the `brief` tag): it
 * writes every morning into one chat, and its prompt turns are cut to a dated line
 * ([compactBriefPrompts]) so the chat reads as a run of delivered briefs.
 */
internal fun isDailyBriefJob(job: ScheduledJobEntity): Boolean =
    job.id == DailyBriefJob.JOB_ID ||
        job.tags?.split(',')?.any { it.trim() == "brief" } == true

/**
 * Brief round - remove the `[System]` delivery directive from the first user turn's
 * text in place (ordinary jobs keep their prompt as the visible task text; the
 * directive itself is machinery and must never show in a chat). No-op - the SAME
 * instance comes back - when the directive is not present, so callers can skip the
 * persist cheaply.
 */
internal fun stripCronDirectiveFromConversation(conversation: Conversation): Conversation {
    val first = conversation.messageNodes.firstOrNull() ?: return conversation
    val userMessage = first.messages.firstOrNull { it.role == MessageRole.USER } ?: return conversation
    val textIndex = userMessage.parts.indexOfFirst { it is UIMessagePart.Text }
    if (textIndex < 0) return conversation
    val text = (userMessage.parts[textIndex] as UIMessagePart.Text).text
    val idx = text.indexOf(CRON_DELIVERY_DIRECTIVE)
    if (idx < 0) return conversation
    val cleaned = withoutPreviousDeliveryNote(
        (text.substring(0, idx) + text.substring(idx + CRON_DELIVERY_DIRECTIVE.length)).trim(),
    )
    val updatedMessage = userMessage.copy(
        parts = userMessage.parts.toMutableList().also {
            it[textIndex] = UIMessagePart.Text(cleaned)
        },
    )
    val updatedMessages = first.messages.map { if (it === userMessage) updatedMessage else it }
    return conversation.copy(
        messageNodes = listOf(first.copy(messages = updatedMessages)) + conversation.messageNodes.drop(1),
        updateAt = Instant.now(),
    )
}

/**
 * The Daily brief writes every morning into the same chat. Each run's prompt turn stays, so the
 * briefs never sit back to back on the wire, but is cut to [label]: the chat hides app-written
 * turns and the model still reads them, so it knows which brief is from which day. Turns already
 * cut are left alone. Also names the chat [title]. The SAME instance comes back when nothing
 * changes.
 */
internal fun compactBriefPrompts(conversation: Conversation, label: String, title: String): Conversation {
    var changed = false
    val nodes = conversation.messageNodes.map { node ->
        val messages = node.messages.map { message ->
            val isMachinery = message.role == MessageRole.USER && message.parts.any {
                it is UIMessagePart.Text && it.text.contains(CRON_DELIVERY_DIRECTIVE)
            }
            if (!isMachinery) return@map message
            changed = true
            message.copy(
                parts = listOf(UIMessagePart.Text(label)),
                appOrigin = message.appOrigin ?: AppOrigin.SCHEDULED_JOB,
            )
        }
        if (messages == node.messages) node else node.copy(messages = messages)
    }
    if (!changed && conversation.title == title) return conversation
    return conversation.copy(messageNodes = nodes, title = title, updateAt = Instant.now())
}

/** What a cut brief prompt says, e.g. "(Daily brief for Tuesday, November 24)". */
internal fun briefRequestLabel(date: java.time.LocalDate = java.time.LocalDate.now()): String =
    BRIEF_LABEL_PREFIX +
        java.time.format.DateTimeFormatter.ofPattern("EEEE, MMMM d", java.util.Locale.ENGLISH).format(date) + ")"

/** The turn an LLM run sends, and the origin it is tagged with. */
internal data class CronRunMessage(val text: String, val appOrigin: String)

/**
 * The delivery directive, then the note about the last delivery when there is one, then the task.
 * A Daily brief's turn is tagged [AppOrigin.DAILY_BRIEF], so its model sees only this run (see
 * [fromLastDailyBrief]); that is why a brief reusing its chat gets the note too. An approval
 * resume ([resumeText]) continues the parked half of its run: it stays a scheduled-job turn, so
 * the cut keeps that half.
 */
internal fun cronRunMessage(prompt: String, previousDelivery: String?, dailyBrief: Boolean, resumeText: String?): CronRunMessage {
    val body = resumeText ?: listOfNotNull(previousDelivery, prompt).joinToString("\n\n")
    val origin = if (dailyBrief && resumeText == null) AppOrigin.DAILY_BRIEF else AppOrigin.SCHEDULED_JOB
    return CronRunMessage(CRON_DELIVERY_DIRECTIVE + "\n\n" + body, origin)
}

/**
 * The slot to stamp into the run row. Manual fires (trigger_job_now) happen at nowMs and
 * are NOT bound to any scheduled slot — stamping them with [jobNextRunAtMs] would poison
 * the next regular fire's replay guard. Natural fires stamp the slot they were enqueued
 * for so a true WorkManager replay still matches.
 */
internal fun computeRunSlot(isManual: Boolean, jobNextRunAtMs: Long?, nowMs: Long): Long =
    if (isManual) nowMs else (jobNextRunAtMs ?: nowMs)

/**
 * A WorkManager replay re-fires the SAME enqueued work request, so a true replay's
 * [slotMs] matches the prior row's exactly. For a natural fire and a boot catch-up, a matching
 * slot with a terminal non-skip row suppresses regardless of age - a slot that already has a
 * result must never execute twice, a Doze-deferred re-run can land hours later, and a catch-up
 * that waited out the natural fire of the same slot (a brief or research run takes 10-20
 * minutes) ran it a second time under the old 10-minute window. Only [isRetry] - the one
 * delayed retry of a failed fire, which repeats a finished slot on purpose - keeps the bounded
 * window. Manual fires never reach this function - the call site skips the guard so the user
 * can always force a fresh fire.
 */
internal fun shouldSuppressAsReplay(
    priorRow: ScheduledJobRunEntity?,
    slotMs: Long,
    nowMs: Long,
    isRetry: Boolean = false,
    windowMs: Long = REPLAY_WINDOW_MS,
    processStartMs: Long = Long.MIN_VALUE,
): Boolean {
    if (priorRow == null) return false
    if (priorRow.scheduledAtMs != slotMs) return false
    // Skips are re-evaluable: a replay re-runs the guards and re-skips inside the window.
    // A cancelled fire never finished its work, so the slot may fire again too.
    if (priorRow.outcome in REPLAY_EXEMPT_OUTCOMES) return false
    if (!isRetry && priorRow.finishedAtMs != null) return true
    // An UNFINISHED row that started before this process cannot
    // be an in-flight run: it is the orphan of a fire killed mid-generation. Suppressing it
    // wrote 'process_killed_replay', consumed the slot and (for a once job) disabled it, so
    // the delivery was silently lost after every process kill. Re-fire instead. The default
    // (MIN_VALUE) keeps the pure function's historical behaviour for callers that have no
    // process clock (tests); the worker passes [processStartMsOf] of its application context.
    if (processStartMs != Long.MIN_VALUE && priorRow.startedAtMs < processStartMs) return false
    return priorRow.startedAtMs >= nowMs - windowMs
}

/**
 * The process-start instant, used to tell an in-flight run from the orphan of a killed one.
 * `AxonApp` records it in `onCreate`; a non-app context (unit tests, a plain mock) has no
 * clock and keeps the historical behaviour (no re-fire decision).
 */
internal fun processStartMsOf(context: android.content.Context): Long =
    processStartMsForTest ?: (context.applicationContext as? me.rerere.rikkahub.AxonApp)?.processStartMs ?: Long.MIN_VALUE

/** Tests run the worker under a plain Application, which has no process clock: they set one here. */
@androidx.annotation.VisibleForTesting
@Volatile
internal var processStartMsForTest: Long? = null

/**
 * The row the replay guard compares against: the newest one of [slotRows] (one job, one slot)
 * that used its slot. Skips and cancelled fires never do. The job's most recent row used to be
 * read instead, so a skip row written in between (a boot catch-up's) hid the slot's real run.
 */
internal fun replayCandidate(slotRows: List<ScheduledJobRunEntity>): ScheduledJobRunEntity? =
    slotRows.filter { it.outcome !in REPLAY_EXEMPT_OUTCOMES }.maxByOrNull { it.startedAtMs }

/** The wall-clock moment the phone booted. */
internal fun bootWallClockMs(nowMs: Long = System.currentTimeMillis()): Long =
    nowMs - android.os.SystemClock.elapsedRealtime()

/** Slack for alarm delivery and for slots that pass while the phone is still booting. */
internal const val MISSED_WHILE_OFF_GRACE_MS = 5L * 60_000L

/**
 * A natural fire for a slot the phone was off for: the slot passed more than the grace before
 * this process started, and before (or just after) the phone booted. WorkManager re-dispatches
 * such an overdue request right after boot, in a race with the boot catch-up, which owns the
 * window. A slot that merely ran late while the phone was on (Doze, standby) is not one, and an
 * unknown process clock never is.
 */
internal fun missedWhileOff(slotMs: Long, processStartMs: Long, bootWallMs: Long, graceMs: Long = MISSED_WHILE_OFF_GRACE_MS): Boolean =
    processStartMs != Long.MIN_VALUE && slotMs < processStartMs - graceMs && slotMs < bootWallMs + graceMs

/**
 * The cancellation heal must only touch a row that is
 * still in flight. The worker's tail re-arms the schedule with ExistingWorkPolicy.REPLACE
 * on its own work name, so WorkManager can cancel the still-finishing worker; when the
 * cancellation lands after the row was finalized ('success' + finishedAtMs set), the old
 * unconditional update overwrote the outcome with 'cancelled' and dismissed the result
 * chip. Heal only when the row is this fire's and has no finishedAtMs yet.
 */
internal fun shouldHealCancelledRun(existing: ScheduledJobRunEntity?, runRowId: String): Boolean =
    existing != null && existing.id == runRowId && existing.finishedAtMs == null

/**
 * Ceiling on how many run-history rows a single job's max_runs can force [trim] to retain.
 * schedule_job only validates max_runs >= 1 (ScheduleJobValidator), so without this cap
 * historyRetentionFor scales with an unbounded max_runs and trim(keep=...) would retain the
 * job's run history essentially forever — the same class of unbounded-row-growth bug
 * [CatchupPlanner.SKIPPED_ROWS_CAP] bounds on the catchup side.
 */
internal const val MAX_HISTORY_RETENTION = 1000

/**
 * A parked approval's stored tool input is no longer display-only: it is
 * the fingerprint the approved grant is bound to, so truncating it would break the match. 64 KiB
 * covers any realistic tool input while keeping the row bounded.
 */
internal const val MAX_STORED_APPROVAL_ARGS_CHARS = 64 * 1024

/**
 * How many run-history rows [ScheduledJobRunDao.trim] must retain for max_runs enforcement
 * to stay correct. boundsExpired() derives the job's progress from
 * [ScheduledJobRunRepository.countSuccessful], which only sees rows that survived trim() —
 * trimming below [maxRuns] silently caps the achievable success count at the trim floor, so
 * a job configured for e.g. 150 runs would fire forever once history reaches 100 rows.
 */
/**
 * The run cap actually enforced. History keeps at most [MAX_HISTORY_RETENTION] runs, so a stored
 * max_runs above it (set before edit_job validated) could never be reached and the job fired
 * forever; the cap is clamped to what history can count.
 */
internal fun effectiveMaxRuns(maxRuns: Int?): Int? = maxRuns?.coerceAtMost(MAX_HISTORY_RETENTION)

internal fun historyRetentionFor(maxRuns: Int?, baseline: Int = 100): Int =
    maxOf(baseline, maxRuns ?: 0).coerceAtMost(MAX_HISTORY_RETENTION)

/**
 * Resolves the slot a fire stamps on its run row. Catchup fires carry the
 * missed regular slot captured at enqueue time ([KEY_CATCHUP_SLOT]); anything else keeps
 * the historic manual/natural rule. Stamping a catchup with the *rewritten* future
 * nextRunAtMs made the real fire for that slot look like a WorkManager replay of the
 * catchup row and get suppressed (one legitimate window skipped right after a reboot).
 */
internal fun resolveScheduledAtMs(
    isManual: Boolean,
    isCatchup: Boolean,
    catchupSlotMs: Long,
    jobNextRunAtMs: Long?,
    nowMs: Long,
): Long = when {
    isCatchup -> catchupSlotMs.takeIf { it > 0L } ?: nowMs
    else -> computeRunSlot(isManual, jobNextRunAtMs, nowMs)
}

/**
 * Pure re-arm planner shared by the replay / quiet-skip / concurrent-skip
 * branches: when the replanned next run is still in the past (the slot that was just
 * suppressed), advance lastRunAtMs past [scheduledAtMs] first so the replan can't land on
 * the same slot again (which would loop back into the skip branch).
 */
internal fun reArmPlan(
    job: ScheduledJobEntity,
    scheduledAtMs: Long,
    nowMs: Long,
    keepOnceSlot: Boolean = false,
): ScheduledJobEntity {
    // A cancelled once job never ran: consuming its only slot disabled it without a run.
    if (keepOnceSlot && job.scheduleType == "once") return job
    val next = CronJobScheduler.nextRunMs(job, nowMs)
    return if (next != null && next <= nowMs) {
        job.copy(lastRunAtMs = maxOf(job.lastRunAtMs ?: 0L, scheduledAtMs))
    } else {
        job
    }
}

/**
 * How many WorkManager retries a catchup fire may
 * spend waiting for the job's running twin before giving up and recording the historic
 * concurrent_skip row. The catchup request carries a LINEAR 30 s backoff
 * (CronBootReceiver), so ~10 attempts cover roughly a 25 min serialization window.
 */
private const val MAX_CATCHUP_RETRIES = 10

/**
 * Tracks which jobs currently have a worker actively running. Prevents two
 * concurrent fires from racing on the same job — the second one writes a
 * 'concurrent_skip' history row and returns immediately.
 */
internal object CronJobRunningTracker {
    private val running = ConcurrentHashMap.newKeySet<String>()
    fun start(jobId: String): Boolean = running.add(jobId)
    fun stop(jobId: String) { running.remove(jobId) }
}

class CronJobWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params), KoinComponent {

    private val repo: ScheduledJobRepository by inject()
    private val runRepo: ScheduledJobRunRepository by inject()
    private val scheduler: CronJobScheduler by inject()
    private val chatService: ChatService by inject()
    private val conversationRepo: ConversationRepository by inject()
    private val settingsStore: SettingsStore by inject()
    private val localTools: LocalTools by inject()
    private val directRunner: DirectModeActionRunner by inject()
    private val agentRunRepo: AgentRunRepository by inject()
    private val cronApprovalDao: me.rerere.rikkahub.data.db.dao.CronApprovalDao by inject()
    private val workflowRepo: me.rerere.rikkahub.workflow.repository.WorkflowRepository by inject()
    private val commitmentStore: me.rerere.rikkahub.data.commitments.CommitmentStore by inject()
    private val journalStore: me.rerere.rikkahub.data.ai.memory.JournalStore by inject()
    private val jobRunDao: me.rerere.rikkahub.data.db.dao.ScheduledJobRunDao by inject()
    private val pinRepository: me.rerere.rikkahub.data.pins.PinnedGrantRepository by inject()

    /** Set by [runLlm]: its failure was the provider or the network, and no tool had started. */
    private var retryableFailure = false

    /** Set by [runLlm]: the run had a pin, so it is sealed and never parks. */
    private var sealedRun = false

    /** Set by [runDirect]: the last action's text, which a Telegram delivery sends. */
    private var directReply: String? = null

    // This fire's input. A worker instance runs one fire, so it holds for the whole of it.
    private val isManual = inputData.getBoolean(KEY_MANUAL, false)
    private val isCatchup = inputData.getBoolean(KEY_CATCHUP, false)
    // Set only on the one delayed retry of a failed fire: the slot it repeats.
    private val retrySlotMs = inputData.getLong(KEY_RETRY_SLOT, 0L)
    private val isRetry = retrySlotMs > 0L
    // Set only on a post-approval resume fire.
    private val approvalResumeId: String? = inputData.getString(KEY_APPROVAL_RESUME)
    // Set only by his own taps (Run now, Retry, Approve). The model's trigger_job_now and another
    // app's RUN_JOB never set it.
    private val ownerAsked = inputData.getBoolean(KEY_OWNER_ASKED, false)

    /** Set by [doWork] before the job is taken: hide notification text on the lock screen. */
    private var hideOnLock = false

    /** Set by [doWork] once this fire holds the job: when it started. */
    private var nowMs = 0L

    /** This fire's run row. */
    private val runRowId = Uuid.random().toString()

    // Assigned once the ledger opens so the cancellation
    // catch below can close it.
    private var openedLedgerId: String? = null

    private val ownerDelivery: me.rerere.rikkahub.data.telegram.TelegramOwnerDelivery by inject()

    /** This run's answer: the last assistant message of [convId]; null when unreadable. */
    private suspend fun llmReply(job: ScheduledJobEntity, convId: Uuid?): String? {
        val id = convId ?: return null
        return try {
            (chatService.peekConversationState(id) ?: conversationRepo.getConversationById(id))
                ?.currentMessages
                ?.lastOrNull { it.role == MessageRole.ASSISTANT }
                ?.toText()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "delivery: reply unreadable for ${job.id}", e)
            null
        }
    }

    /** The job's pins that may act on this fire; none when they cannot be read (fails closed). */
    private suspend fun validPins(job: ScheduledJobEntity): List<me.rerere.rikkahub.data.db.entity.PinnedGrantEntity> = try {
        pinRepository.validPinsFor(job)
    } catch (e: android.database.SQLException) {
        Log.w(TAG, "pins unreadable for ${job.id}; this run gets none", e)
        emptyList()
    }

    /** Expedited runs on older Android start as a foreground service with this notice. */
    override suspend fun getForegroundInfo(): androidx.work.ForegroundInfo =
        BackgroundRunForeground.foregroundInfo(
            applicationContext,
            applicationContext.getString(R.string.background_run_fgs_title),
            id,
        )

    override suspend fun doWork(): Result {
        // A WorkManager-only wakeup must not race a staged restore install.
        bootRestoreGate.await()
        // The exact alarm and a re-arm that spares a running fire check "nothing running" and
        // then replace under this gate. A fire started in between waits here and is stopped by
        // that replace before it has written anything; the new request takes over.
        cronFireGate.withLock { }
        if (isStopped) return Result.success()
        currentCoroutineContext().ensureActive()
        val jobId = inputData.getString(KEY_JOB_ID) ?: return Result.failure()
        // Retire parked approvals past their TTL on every fire.
        // Without this a parked row stayed answerable forever: its notification lingered in the
        // shade, the job read as "waiting" indefinitely, and the conversation it pointed at was
        // long gone. Cheap (one indexed UPDATE) and it covers both "device off for a week" and
        // "the user ignored the shade".
        runCatching {
            expireStaleApprovals(cronApprovalDao) { runId ->
                // Close the run and its LEDGER row too, terminally and honestly: failed when its
                // parked row names a read refused as not present (the failure notification names
                // the pin it needs). Without the ledger close the parked row stayed in-flight
                // forever and boot recovery later called it a crash.
                closeExpiredPark(runRepo, agentRunRepo, runId, System.currentTimeMillis()) { failed ->
                    repo.getById(failed.jobId)?.let { job ->
                        postFailureNotification(
                            jobId = job.id,
                            jobName = job.name,
                            errorMessage = "failed: ${failed.errorMessage.orEmpty()}",
                            conversationId = failed.conversationId,
                            hideOnLockScreen = settingsStore.settingsFlowRaw.first().displaySetting.hideNotificationContentOnLockScreen,
                        )
                    }
                }
            }
        }
            .onFailure { Log.w(TAG, "stale approval sweep failed", it) }
        // Load-guarded once per run; drives the lock-screen variant on
        // every chip this fire posts.
        hideOnLock = settingsStore.settingsFlowRaw.first()
            .displaySetting.hideNotificationContentOnLockScreen

        if (!CronJobRunningTracker.start(jobId)) return concurrentSkip(jobId)

        nowMs = System.currentTimeMillis()

        try {
            val job = repo.getById(jobId) ?: return Result.success()
            // A job that is off runs only when he asks for it. A one-time job is off from its first run
            // on, also when that run stopped to ask him, and a job that kept failing switched itself
            // off: his Approve and his Retry ended here without a word.
            if (!job.enabled && !ownerAsked) return Result.success()
            val scheduledAtMs = gate(jobId, job) ?: return Result.success()
            return run(jobId, job, scheduledAtMs)
        } catch (t: kotlinx.coroutines.CancellationException) {
            healCancelled(jobId)
            throw t
        } catch (t: Throwable) {
            healCrashed(jobId, t)
            throw t
        } finally {
            CronJobRunningTracker.stop(jobId)
            LiveWork.unregister(LiveWork.Kind.CRON_RUN, runRowId)
        }
    }

    /** Another fire holds this job: a catch-up or an approved run waits for it, any other fire records a skip. */
    private suspend fun concurrentSkip(jobId: String): Result {
        val skippedAtMs = System.currentTimeMillis()
        // A catchup fire that loses the in-process
        // race must not be consumed silently: fire_all staggers N fires by 2 s while an
        // LLM run holds the tracker for minutes, so every fire after #1 used to die here
        // as concurrent_skip (or process_killed_replay). WorkManager backoff re-runs this
        // same request until the running twin finishes; bounded by MAX_CATCHUP_RETRIES,
        // with the historic skip row kept as the terminal fallback.
        if (isCatchup && !isManual && runAttemptCount < MAX_CATCHUP_RETRIES) {
            return Result.retry()
        }
        // His Approve waits for the running fire to end, however long that takes: a skip here used
        // the approval up, and the run it was for said "waiting for approval" for good.
        if (approvalResumeId != null) return Result.retry()
        recordRun(jobId, scheduledAtMs = skippedAtMs,
            outcome = "concurrent_skip", mode = "?", convId = null, errorMessage = null)
        // When a MANUAL run holds the job, its tail never re-arms (gated
        // on !isManual) and this early return consumes the natural request: the job
        // would stay enabled with no pending WorkManager request until a reboot or an
        // edit. Re-arm from here for natural fires; a natural twin re-arms at its own
        // tail anyway, and the later of the two re-arms replaces the earlier.
        // A retry or a catch-up runs under its own work name, so losing here consumes
        // nothing under the job's name and leaves nothing to re-arm; a re-arm from it would
        // replace the job's work and so cancel the natural fire that holds the job, mid-run.
        if (!isManual && !isCatchup && !isRetry) {
            runCatching { repo.getById(jobId) }.getOrNull()?.let { job ->
                reArmPastSlot(
                    job = job,
                    scheduledAtMs = job.nextRunAtMs ?: skippedAtMs,
                    context = "concurrent-skip",
                )
            }
        }
        return Result.success()
    }

    /**
     * The checks a fire passes before it runs: the job's bounds, the pause and quiet hours, the
     * global daily cap, the replay guard and the job's own daily cap. Returns the slot the fire
     * runs for, or null when a check stopped it (that path has recorded and re-armed already).
     */
    private suspend fun gate(jobId: String, job: ScheduledJobEntity): Long? {
        // Bounds re-check (defends against a stale enqueue surviving a job edit). Not for a run he
        // approved: it is the parked run going on, and he has just said yes to it.
        if (approvalResumeId == null && boundsExpired(job, nowMs)) {
            // This disable used to be silent AND kept a stale next-run
            // timestamp. Null the timestamp, and when this was a MANUAL fire answer it
            // (the run-now flow said "queued" while nothing ran and no row appeared).
            repo.update(job.copy(enabled = false, nextRunAtMs = null))
            if (isManual) {
                postFailureNotification(
                    jobId = job.id,
                    jobName = job.name,
                    errorMessage = applicationContext.getString(R.string.cron_notif_expired_message),
                    conversationId = null,
                    title = applicationContext.getString(R.string.cron_notif_expired_title),
                    hideOnLockScreen = hideOnLock,
                )
            }
            return null
        }

        // Slot stamp: manual fires use nowMs (they aren't bound to a scheduled slot);
        // natural fires use job.nextRunAtMs so a true WorkManager replay can be detected.
        // Catchup fires carry the slot captured at enqueue time
        // (before the boot rewrite of nextRunAtMs); the historic rule is unchanged for
        // everything else (see resolveScheduledAtMs).
        // A retry keeps the slot of the fire it repeats, so the history counts them as one.
        val scheduledAtMs = if (isRetry) retrySlotMs else resolveScheduledAtMs(
            isManual = isManual,
            isCatchup = isCatchup,
            catchupSlotMs = inputData.getLong(KEY_CATCHUP_SLOT, 0L),
            jobNextRunAtMs = job.nextRunAtMs,
            nowMs = nowMs,
        )

        // A recurring job's natural fire for a slot the phone was off for is the boot catch-up's
        // to decide. Unless the job catches up by firing, it is recorded as skipped (once: the
        // boot catch-up may have written the row already) and the job re-armed. It used to run
        // anyway when WorkManager started it before the boot receiver could replace it, so the
        // Daily brief ("skip") arrived late and its history also showed the slot skipped.
        if (!isManual && !isCatchup && !isRetry && job.scheduleType == "cron" && !job.catchup.startsWith("fire_") &&
            missedWhileOff(scheduledAtMs, processStartMsOf(applicationContext), bootWallClockMs(nowMs))
        ) {
            val recorded = runCatching { runRepo.latestSkippedSlotMs(jobId) }
                .onFailure { Log.w(TAG, "skipped-slot read failed for $jobId", it) }
                .getOrNull()?.let { it >= scheduledAtMs } == true
            if (!recorded) {
                recordRun(jobId, scheduledAtMs = scheduledAtMs, outcome = "skipped_catchup", mode = job.mode, convId = null, errorMessage = null)
            }
            reArmPastSlot(job = job, scheduledAtMs = scheduledAtMs, context = "missed-while-off")
            return null
        }

        // The global pause and quiet hours were only applied when a fire was ARMED, and from a
        // settings snapshot that is still the placeholder right after a cold start. A fire
        // armed before the pause, the exact alarm and a boot catch-up all ran straight
        // through. Check again now, from the loaded settings. Manual runs and approval
        // resumes are the user's own request and always go ahead.
        if (!isManual) {
            val gates = settingsStore.settingsFlowRaw.first()
            val skip = automationSkipReason(
                nowMs = nowMs,
                pausedUntilMs = gates.automationsPausedUntilMs,
                // Quiet hours defer recurring jobs only, like effectiveRunDelayMs: a one-time
                // moment the user picked is kept.
                quietStartHour = gates.automationQuietStartHour.takeIf { job.scheduleType == "cron" },
                quietEndHour = gates.automationQuietEndHour,
            )
            if (skip != null) {
                recordRun(
                    jobId,
                    scheduledAtMs = scheduledAtMs,
                    outcome = if (skip == AutomationSkip.PAUSED) "skipped_paused" else "skipped_quiet",
                    mode = job.mode,
                    convId = null,
                    errorMessage = null,
                )
                // schedule() applies the same gates when it arms, so this pushes the next fire
                // past the pause or the quiet window. A catch-up runs under its own name and
                // must not replace a natural fire that is running.
                scheduler.schedule(job, replaceRunning = !isCatchup)
                return null
            }
            // The global daily cap on background runs (scheduled jobs and workflows
            // together), so one runaway schedule cannot run all day. 0 = no cap.
            val cap = gates.headlessMaxRunsPerDay
            if (cap > 0) {
                val ranToday = runCatching { headlessRunsSince(runRepo, workflowRepo, dailyCapStartMs(nowMs)) }
                    .onFailure { Log.w(TAG, "global daily cap count failed for $jobId", it) }
                    .getOrDefault(0)
                if (dailyCapReached(cap, ranToday)) {
                    recordRun(
                        jobId,
                        scheduledAtMs = scheduledAtMs,
                        outcome = "skipped_cap",
                        mode = job.mode,
                        convId = null,
                        errorMessage = "daily limit of $cap background runs reached",
                    )
                    reArmAfterCap(job = job, scheduledAtMs = scheduledAtMs, nowMs = nowMs, context = "global-cap")
                    return null
                }
            }
        }

        // Replay guard runs BEFORE the optimistic insert, else the insert self-matches.
        // Manual fires skip the guard so the user can always force a fresh fire.
        if (!isManual) {
            // Slot-exact: this slot's own rows, not whichever row the job wrote last.
            val priorRow = replayCandidate(runRepo.getForSlot(jobId, scheduledAtMs))
            // A retry repeats a finished slot on purpose; only a fresh duplicate of it inside the
            // replay window is suppressed.
            if (shouldSuppressAsReplay(
                    priorRow,
                    scheduledAtMs,
                    nowMs,
                    isRetry = isRetry,
                    processStartMs = processStartMsOf(applicationContext),
                )
            ) {
                Log.w(TAG, "doWork: suppressing likely WorkManager replay for $jobId " +
                        "(prior row ${priorRow!!.id} same scheduledAtMs=$scheduledAtMs outcome=${priorRow.outcome})")
                runRepo.insert(ScheduledJobRunEntity(
                    id = runRowId,
                    jobId = jobId,
                    mode = job.mode,
                    scheduledAtMs = scheduledAtMs,
                    startedAtMs = nowMs,
                    finishedAtMs = nowMs,
                    outcome = "process_killed_replay",
                    conversationId = null,
                    errorMessage = "duplicate fire suppressed (prior run ${priorRow.id})",
                ))
                // Full-protocol round - the tail that advances the schedule never ran
                // for the killed attempt, so the job row still points at this past slot
                // with no pending work request: without this re-arm the job silently
                // never fires again until a reboot or a manual edit. A slot that is
                // still in the past (once jobs; tight intervals) must not be re-fired
                // immediately - that would loop back into this same branch - so advance
                // lastRunAtMs past the suppressed slot first.
                reArmPastSlot(job = job, scheduledAtMs = scheduledAtMs, context = "replay")
                return null
            }
        }

        // Per-job DAILY cap. Counts runs that actually STARTED
        // today (any outcome), so a failing/timing-out high-frequency job cannot burn
        // money all day. A capped slot records a skip row and re-arms the next natural
        // slot instead of silently disappearing. An approved run was counted when it parked: with a
        // cap of one a day it could never go on.
        if (approvalResumeId != null) return scheduledAtMs
        val dayStartMs = me.rerere.rikkahub.service.dailyCapStartMs(nowMs)
        val startedToday = runCatching { runRepo.countStartedSince(jobId, dayStartMs) }
            .onFailure { Log.w(TAG, "daily-cap count failed for $jobId", it) }
            .getOrDefault(0)
        if (me.rerere.rikkahub.service.dailyCapReached(job.maxRunsPerDay, startedToday)) {
            Log.w(TAG, "doWork: daily run cap ${job.maxRunsPerDay} reached for $jobId (started today: $startedToday)")
            recordRun(
                jobId,
                scheduledAtMs = scheduledAtMs,
                outcome = "skipped_daily_cap",
                mode = job.mode,
                convId = null,
                errorMessage = "daily run cap ${job.maxRunsPerDay} reached (started today: $startedToday)",
            )
            if (!isManual) reArmAfterCap(job = job, scheduledAtMs = scheduledAtMs, nowMs = nowMs, context = "daily-cap")
            return null
        }
        return scheduledAtMs
    }

    /** Opens this fire's run row, running chip and ledger row, runs the job, then [record]s the end. */
    private suspend fun run(jobId: String, job: ScheduledJobEntity, scheduledAtMs: Long): Result {
        // Optimistic insert — outcome will be overwritten on completion. Registered live
        // until this worker returns, so the launch sweep never flips a long run of this
        // process (the 30-minute age rule alone did).
        LiveWork.register(LiveWork.Kind.CRON_RUN, runRowId)
        runRepo.insert(ScheduledJobRunEntity(
            id = runRowId,
            jobId = jobId,
            mode = job.mode,
            scheduledAtMs = scheduledAtMs,
            startedAtMs = nowMs,
            finishedAtMs = null,
            outcome = "success",                          // optimistic
            conversationId = null,
            errorMessage = null,
        ))
        // The parked run goes on as this one, so it no longer waits for his answer.
        approvalResumeId?.let { id ->
            runCatching { closeApprovedPark(cronApprovalDao, runRepo, agentRunRepo, id, nowMs) }
                .onFailure { Log.w(TAG, "approved run's first half not closed for $jobId", it) }
        }
        // Live Updates round - promoted-ongoing chip while the job runs; replaced by
        // the failure notification (same id) or cancelled on success.
        postRunningNotification(jobId, job.name)

        // Phase 24 — open the cross-pillar ledger row alongside the domain detail row.
        // domain_id is keyed per-fire (jobId:slot) so a replay or a later fire of the
        // same job is a distinct ledger row. Best-effort: ledger failures never break the
        // cron run.
        val ledgerId = agentRunRepo.open(
            kind = AgentRunKind.Cron,
            domainId = "$jobId:$scheduledAtMs",
            metadata = buildJsonObject {
                put("job_name", job.name)
                put("mode", job.mode)
                put("manual", isManual)
            },
        )
        openedLedgerId = ledgerId

        val (outcome, errorMessage, convIdMaybe) = when (job.mode) {
            "llm"    -> runLlm(job, approvalResumeId)
            "direct" -> runDirect(job)
            else     -> Triple("failed", "unknown_mode:${job.mode}", null)
        }
        return record(jobId, job, scheduledAtMs, ledgerId, outcome, errorMessage, convIdMaybe)
    }

    /**
     * Ends the run: parks it or finishes its row and ledger row, delivers to Telegram, queues a
     * retry or pauses the job, posts the end notice, then advances, trims and re-arms the job.
     */
    private suspend fun record(
        jobId: String,
        job: ScheduledJobEntity,
        scheduledAtMs: Long,
        ledgerId: String,
        outcome: String,
        errorMessage: String?,
        convIdMaybe: Uuid?,
    ): Result {
        // Park on demand: a run that hit a headless-blocked tool parks
        // as awaiting_approval when the job asked. The approval notification resumes the
        // run once with a grant for exactly that tool. A sealed run never parks (parksOnBlock).
        val parkedTool = if (parksOnBlock(job.askPolicy, job.mode, sealedRun) && convIdMaybe != null) {
            runCatching { chatService.peekConversationState(convIdMaybe) ?: conversationRepo.getConversationById(convIdMaybe) }
                .onFailure { Log.w(TAG, "park check: conversation read failed for ${job.id}", it) }
                .getOrNull()
                ?.let { me.rerere.rikkahub.service.blockedToolFromConversation(it) }
        } else {
            null
        }
        val parkedApprovalId = parkedTool?.let { blocked ->
            val approvalId = "cronappr_${jobId}_${System.currentTimeMillis()}"
            runCatching {
                cronApprovalDao.insert(
                    me.rerere.rikkahub.data.db.entity.CronApprovalEntity(
                        id = approvalId,
                        jobId = jobId,
                        conversationId = convIdMaybe.toString(),
                        toolName = blocked.toolName,
                        // The stored args are no longer display-only:
                        // they are the fingerprint the approved grant is bound to, so they
                        // must survive intact. 64 KiB covers any realistic tool input while
                        // keeping the row bounded; a longer input simply cannot resume under
                        // this approval (signature mismatch -> the run stays blocked).
                        argsJson = blocked.argsJson.take(MAX_STORED_APPROVAL_ARGS_CHARS),
                        runId = runRowId,
                        createdAtMs = System.currentTimeMillis(),
                        status = "parked",
                    ),
                )
                me.rerere.rikkahub.service.postCronApprovalNotification(
                    context = applicationContext,
                    approvalId = approvalId,
                    jobName = job.name,
                    toolName = blocked.toolName,
                    argsJson = blocked.argsJson,
                )
            }.onFailure { Log.w(TAG, "park insert failed for ${job.id}", it) }.getOrNull() ?: approvalId
            approvalId
        }
        // A personal read refused because nobody present asked for it (this job has no pin for
        // it): the run failed, and its row names the read and the pin it needs, so the failure
        // notification and the auto-pause apply instead of a quiet "Success". A run that parks
        // keeps it on its row, and the resumed run carries it from there.
        val refusedRead = if (convIdMaybe != null && job.mode == "llm") {
            val conversation = runCatching { chatService.peekConversationState(convIdMaybe) ?: conversationRepo.getConversationById(convIdMaybe) }
                .onFailure { Log.w(TAG, "not-present check: conversation read failed for ${job.id}", it) }
                .getOrNull()
            val carriedError = approvalResumeId?.let { id ->
                runCatching { cronApprovalDao.getById(id)?.runId?.let { runRepo.getById(it)?.errorMessage } }
                    .onFailure { Log.w(TAG, "not-present check: parked run unreadable for ${job.id}", it) }
                    .getOrNull()
            }
            me.rerere.rikkahub.service.runRefusedRead(conversation, carriedError)
        } else {
            null
        }
        val (finalOutcome, finalError) = me.rerere.rikkahub.service.cronRunEnd(outcome, errorMessage, parkedTool?.toolName, refusedRead)

        runRepo.update(ScheduledJobRunEntity(
            id = runRowId,
            jobId = jobId,
            mode = job.mode,
            scheduledAtMs = scheduledAtMs,
            startedAtMs = nowMs,
            finishedAtMs = System.currentTimeMillis(),
            outcome = finalOutcome,
            conversationId = convIdMaybe?.toString(),
            errorMessage = finalError?.take(500),
        ))
        cancelRunningNotification(jobId)

        // The app, not the model, sends the answer to his own Telegram chat; the result
        // goes in the run's delivery column, never its outcome.
        if (me.rerere.rikkahub.data.telegram.deliversToOwnerTelegram(job, finalOutcome)) {
            val reply = if (job.mode == "llm") llmReply(job, convIdMaybe) else directReply
            // Recorded inside the delivery's own step, so the next run's cap check sees it.
            val recordDelivery: suspend (String) -> Unit = { delivery ->
                try {
                    jobRunDao.setDelivery(runRowId, delivery)
                } catch (e: android.database.SQLException) {
                    Log.w(TAG, "delivery result not recorded for ${job.id}", e)
                }
            }
            // A delivery problem never turns the finished run into a crash.
            try {
                ownerDelivery.deliver(job.name, reply.orEmpty(), record = recordDelivery)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "delivery to Telegram failed for ${job.id}", e)
                recordDelivery(me.rerere.rikkahub.data.telegram.TelegramOwnerDelivery.FAILED)
            }
        }

        // Phase 24 — mirror the terminal outcome into the cross-pillar ledger. Cron
        // outcomes map to: success → succeeded; timed_out / failed / unknown → failed.
        // (concurrent_skip / skipped_catchup / process_killed_replay never reach here —
        // they early-return before the ledger row is opened.)
        // A parked run is NOT terminal, and `markTerminal` drops a
        // non-terminal status with a log line. That left the ledger row `running` for as long
        // as the device stayed up, then boot recovery stamped it `process_lost` ("process
        // killed mid-run") - a decision the user never made, recorded as a crash.
        if (parkedTool != null) {
            agentRunRepo.setStatus(
                id = ledgerId,
                status = AgentRunStatus.awaiting_approval,
                lastError = "awaiting approval: ${parkedTool.toolName}",
            )
        } else {
            agentRunRepo.markTerminal(
                id = ledgerId,
                status = if (finalOutcome == "success") AgentRunStatus.succeeded else AgentRunStatus.failed,
                lastError = if (finalOutcome == "success") null else "$finalOutcome: ${finalError.orEmpty()}",
            )
        }

        // An outage longer than the in-turn retries used to cost the whole slot (for a
        // daily brief, the day). A recurring job's natural fire that failed on the provider
        // or the network, before any tool ran, gets one more try a little later; it is quiet
        // until then, and the retry reports for both.
        val retryQueued = parkedTool == null && shouldRetryFailedFire(
            outcome = finalOutcome,
            retryable = retryableFailure,
            scheduleType = job.scheduleType,
            isManual = isManual,
            isRetry = isRetry,
        ) && try {
            scheduler.scheduleRetry(job.id, job.mode, scheduledAtMs, CRON_RETRY_DELAY_MS)
            true
        } catch (e: IllegalStateException) {
            Log.w(TAG, "retry enqueue failed for ${job.id}", e)
            false
        }
        // A job that keeps failing (a revoked key, a removed model) used to fail every day
        // forever. After CRON_AUTO_PAUSE_AFTER failed slots in a row it pauses itself.
        val autoPausePrefs = applicationContext.getSharedPreferences(AUTO_PAUSE_PREFS, Context.MODE_PRIVATE)
        val autoPause = !isManual && !retryQueued && parkedTool == null &&
            (finalOutcome == "failed" || finalOutcome == "timed_out") && job.scheduleType == "cron" &&
            consecutiveFailedSlots(
                try {
                    runRepo.getRecent(jobId, 30)
                } catch (e: android.database.SQLException) {
                    Log.w(TAG, "failure streak read failed for ${job.id}", e)
                    emptyList()
                },
                sinceMs = autoPausePrefs.getLong(job.id, 0L),
            ) >= CRON_AUTO_PAUSE_AFTER
        if (autoPause) autoPausePrefs.edit { putLong(job.id, System.currentTimeMillis()) }

        // Failure notification (post once per failure; the existing channel handles dedup).
        // A parked run skips this: its approval chip owns the slot. A queued retry speaks
        // for itself when it ends.
        if (finalOutcome != "success" && parkedTool == null && !retryQueued) {
            val failure = "$finalOutcome: ${finalError.orEmpty()}"
            // Pass the diagnostic conversation so the failure chip is tappable.
            postFailureNotification(
                jobId = job.id,
                jobName = job.name,
                errorMessage = if (autoPause) {
                    applicationContext.getString(R.string.cron_notif_auto_paused_message, failure)
                } else {
                    failure
                },
                conversationId = convIdMaybe?.toString(),
                title = if (autoPause) applicationContext.getString(R.string.cron_notif_auto_paused_title) else null,
                hideOnLockScreen = hideOnLock,
            )
        }

        // Success delivery (companion reach-out round): the result preview + deep link
        // replace the cancelled running chip in the SAME notification slot. Gated by the
        // Scheduled jobs setting; LLM runs only (direct runs have no conversation).
        if (finalOutcome == "success" && job.mode == "llm" && settingsStore.settingsFlowRaw.first().cronNotifyOnSuccess) {
            val snippet = convIdMaybe?.let { id ->
                // Live-first: the durable row lags the session by ~2s after a job
                // clears; reading it here showed "Finished" instead of the answer.
                runCatching { chatService.peekConversationState(id) ?: conversationRepo.getConversationById(id) }
                    .onFailure { Log.w(TAG, "success-notify snippet read failed for ${job.id}", it) }
                    .getOrNull()
            }.let(::completionSnippet)
            postSuccessNotification(job, convIdMaybe?.toString(), snippet, hideOnLock)
        }

        // Manual fires (trigger_job_now) are bonus — they get a history row but
        // don't bump runs_so_far or lastRunAtMs (per spec Decision 13). The regular
        // schedule continues unaffected.
        if (!isManual) {
            // Derive runsSoFar from the authoritative success-count query (post-update,
            // so the final outcome is already committed) rather than incrementing the
            // cached field — this avoids runsSoFar drift after a replay.
            val newRunsSoFar = if (finalOutcome == "success") runRepo.countSuccessful(job.id)
                               else job.runsSoFar
            val maxReached = effectiveMaxRuns(job.maxRuns)?.let { newRunsSoFar >= it } == true
            val disable = job.scheduleType == "once" || maxReached || autoPause
            // The snapshot above is minutes old, so write ONLY the
            // columns this run owns. The previous job.copy(...) + repo.update() rewrote the
            // whole row: a disable / rename / prompt edit made while the run was going was
            // reverted, and the stale schedule was re-armed. applyRunOutcome can only turn
            // `enabled` off, never back on, and rearmById reads the row as it is now.
            repo.applyRunOutcome(
                id = job.id,
                lastRunAtMs = nowMs,
                runsSoFar = newRunsSoFar,
                disable = disable,
            )
        }

        // Trim history at the end so this row's insert/update is reflected in the cap.
        runRepo.trim(jobId, keep = historyRetentionFor(job.maxRuns))
        // Last: re-arming replaces the work running under this job's name, so it cancels
        // this worker. Before the trim, the history trim never ran.
        if (!isManual) scheduler.rearmById(job.id)

        return Result.success()
    }

    /** The cancellation ending of [doWork]; the caller rethrows. */
    private suspend fun healCancelled(jobId: String) {
        // A cancelled/killed worker (WorkManager stop, app
        // kill, stopGeneration) used to leave the promoted-ongoing chip up forever, the
        // optimistic run row unfinished and the schedule un-re-armed. Heal all three
        // under NonCancellable before the cancellation unwinds.
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            // A late cancellation (the tail's own
            // REPLACE re-arm cancelling this worker) can land AFTER the run row was
            // finalized; healing it then overwrote 'success' with 'cancelled' and
            // dismissed the just-posted result chip. Only heal a still-in-flight row,
            // and only dismiss the running chip when a heal actually happened.
            val healed = runCatching { runRepo.getMostRecent(jobId) }
                .onFailure { Log.w(TAG, "cancel-path run row read failed", it) }
                .getOrNull()
                ?.let { existing ->
                    if (shouldHealCancelledRun(existing, runRowId)) {
                        runCatching {
                            runRepo.update(
                                existing.copy(
                                    finishedAtMs = System.currentTimeMillis(),
                                    outcome = "cancelled",
                                    errorMessage = "worker cancelled mid-run",
                                ),
                            )
                        }.onFailure { Log.w(TAG, "cancel-path run row write failed", it) }
                        true
                    } else {
                        false
                    }
                } ?: false
            if (healed) runCatching { cancelRunningNotification(jobId) }
            openedLedgerId?.let { id ->
                runCatching { agentRunRepo.markTerminal(id, AgentRunStatus.failed, "cancelled") }
                    .onFailure { Log.w(TAG, "cancel-path ledger write failed", it) }
            }
            runCatching {
                repo.getById(jobId)?.let { job ->
                    // A once job re-fires as soon as it can; a recurring job moves on.
                    reArmPastSlot(job, job.nextRunAtMs ?: nowMs, "cancelled", keepOnceSlot = true)
                }
            }.onFailure { Log.w(TAG, "cancel-path re-arm failed", it) }
        }
    }

    /** The ending of [doWork] for any other throwable [t]; the caller rethrows. */
    private suspend fun healCrashed(jobId: String, t: Throwable) {
        // An unexpected failure (Room write, WorkManager enqueue) used to
        // escape doWork: WorkManager marked the work failed WITHOUT a re-arm, leaving the
        // job enabled with a past nextRunAt and no pending work until reboot. Heal the
        // run row, close the ledger and re-arm, then rethrow.
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            runCatching { runRepo.getMostRecent(jobId) }
                .onFailure { Log.w(TAG, "throwable-path run row read failed", it) }
                .getOrNull()
                ?.let { existing ->
                    if (shouldHealCancelledRun(existing, runRowId)) {
                        runCatching {
                            runRepo.update(
                                existing.copy(
                                    finishedAtMs = System.currentTimeMillis(),
                                    outcome = "failed",
                                    errorMessage = "worker crashed: ${t.message ?: t.javaClass.simpleName}",
                                ),
                            )
                        }.onFailure { Log.w(TAG, "throwable-path run row write failed", it) }
                    }
                }
            openedLedgerId?.let { id ->
                runCatching { agentRunRepo.markTerminal(id, AgentRunStatus.failed, "worker crashed") }
                    .onFailure { Log.w(TAG, "throwable-path ledger write failed", it) }
            }
            runCatching {
                repo.getById(jobId)?.let { job ->
                    reArmPastSlot(job, job.nextRunAtMs ?: nowMs, "crashed")
                }
            }.onFailure { Log.w(TAG, "throwable-path re-arm failed", it) }
        }
    }

    /**
     * Checks whether a job has expired before executing.
     *
     * For max_runs we count FINISHED 'success' rows in the DB rather than trusting
     * job.runsSoFar — this makes max_runs immune to the replay race where the process is
     * killed after the run row is inserted (outcome='success') but before repo.update()
     * persists runsSoFar+1. The count excludes unfinished
     * (optimistic) rows, so a run killed mid-execute never consumes a max_runs slot — the
     * replay guard already prevents the same slot from re-firing.
     */
    private suspend fun boundsExpired(job: ScheduledJobEntity, nowMs: Long): Boolean {
        if (job.endAtUnixMs != null && nowMs > job.endAtUnixMs) return true
        effectiveMaxRuns(job.maxRuns)?.let { cap ->
            if (runRepo.countSuccessful(job.id) >= cap) return true
        }
        return false
    }

    /**
     * Advances the schedule past a suppressed/skipped slot and re-arms,
     * mirroring the historic replay/quiet logic; used by every skip-ish early return so a
     * consumed request never leaves the job enabled with no pending work.
     */
    private suspend fun reArmPastSlot(
        job: ScheduledJobEntity,
        scheduledAtMs: Long,
        context: String,
        keepOnceSlot: Boolean = false,
    ) {
        if (!job.enabled) return
        val now = System.currentTimeMillis()
        runCatching {
            val advanced = reArmPlan(job, scheduledAtMs, now, keepOnceSlot)
            if (CronJobScheduler.nextRunMs(advanced, now) == null) {
                repo.update(advanced.copy(
                    enabled = if (job.scheduleType == "once") false else advanced.enabled,
                    nextRunAtMs = null,
                ))
            } else {
                scheduler.schedule(advanced)
            }
        }.onFailure { Log.w(TAG, "$context re-arm failed for ${job.id}", it) }
    }

    /**
     * A daily cap skipped this fire. A recurring job takes its next slot. A one-time job has no
     * next slot, so taking it disabled the reminder without it ever running: it moves to just
     * after midnight instead, when the caps count from zero again.
     */
    private suspend fun reArmAfterCap(job: ScheduledJobEntity, scheduledAtMs: Long, nowMs: Long, context: String) {
        if (job.scheduleType != "once") return reArmPastSlot(job = job, scheduledAtMs = scheduledAtMs, context = context)
        if (!job.enabled) return
        runCatching { scheduler.schedule(job.copy(atUnixMs = capDeferredOnceAtMs(nowMs))) }
            .onFailure { Log.w(TAG, "$context deferral failed for ${job.id}", it) }
    }

    private suspend fun stripMachineryFor(job: ScheduledJobEntity, convId: Uuid) {
        when {
            // Through ChatService, not the repo: the strip must also update the live
            // session or the post-done aux saves (title) revert it.
            isDailyBriefJob(job) -> chatService.stripDailyBriefPrompt(convId, title = job.name)
            else -> chatService.stripCronDeliveryDirective(convId)
        }
    }

    private suspend fun stripMachineryBestEffort(job: ScheduledJobEntity, convId: Uuid) {
        runCatching { stripMachineryFor(job, convId) }
            .onFailure { Log.w(TAG, "runLlm: prompt strip failed for ${job.id}", it) }
    }

    /** The last successful run's reply as a [previousDeliveryNote], or null (first run, chat deleted). */
    private suspend fun previousDelivery(job: ScheduledJobEntity): String? = runCatching {
        val last = runRepo.getRecent(job.id, 10)
            .firstOrNull { it.outcome == "success" && it.conversationId != null } ?: return@runCatching null
        val conv = conversationRepo.getConversationById(Uuid.parse(last.conversationId!!)) ?: return@runCatching null
        // The brief's shared chat: the reply that run delivered, not a later failed try or a
        // follow-up answer written under it since.
        val reply = deliveredReply(conv.currentMessages, deliveredAtMs = last.finishedAtMs)?.toText() ?: return@runCatching null
        previousDeliveryNote(reply, last.finishedAtMs ?: last.startedAtMs)
    }.onFailure { Log.w(TAG, "runLlm: previous delivery read failed for ${job.id}", it) }.getOrNull()

    /**
     * The chat the Daily brief's last delivery went to, when it still exists, belongs to the
     * same assistant and is not busy with a reply right now; null = start a new chat. A chat
     * the owner deleted is never searched past: deleting it starts the brief fresh.
     */
    private suspend fun briefChatToReuse(job: ScheduledJobEntity, assistantId: Uuid): Uuid? = runCatching {
        val last = runRepo.getRecent(job.id, 10)
            .firstOrNull { it.outcome == "success" && it.conversationId != null } ?: return@runCatching null
        val id = Uuid.parse(last.conversationId!!)
        val conv = briefChatNow(chatService, conversationRepo, id) ?: return@runCatching null
        val reusable = briefChatReusable(conv, chatService.queueState(id))
        id.takeIf { reusable && conv.assistantId == assistantId && it !in chatService.generatingConversationIds() }
    }.onFailure { Log.w(TAG, "brief: last chat unreadable; this brief starts a new one", it) }.getOrNull()

    /** M5 - the day's known loops, checks and failures for the brief; "" when there are none or they cannot be read. */
    private suspend fun dayContextBlock(): String = runCatching {
        val context = me.rerere.rikkahub.data.brief.DayContext.gather(commitmentStore, journalStore, jobRunDao, repo)
        context.render().takeIf { it.isNotEmpty() }?.let { "\n\n$it" }.orEmpty()
    }.onFailure { Log.w(TAG, "brief: day context unreadable; the brief runs without it", it) }.getOrDefault("")

    private suspend fun runLlm(
        job: ScheduledJobEntity,
        approvalResumeId: String? = null,
    ): Triple<String, String?, Uuid?> {
        val storedPrompt = job.prompt ?: return Triple("failed", "missing_prompt_for_llm_mode", null)
        // M5 - the morning brief starts from what the app already knows about the day.
        val prompt = if (isDailyBriefJob(job)) storedPrompt + dayContextBlock() else storedPrompt
        val assistantUuid = runCatching { Uuid.parse(job.assistantId) }.onFailure { me.rerere.rikkahub.data.ai.tools.logReadbackFailure(it) }.getOrNull()
            ?: return Triple("failed", "bad_assistant_id:${job.assistantId}", null)

        // A resume reuses the parked conversation instead of a fresh one,
        // grants the approved tool for this run only, and sends a continuation directive
        // rather than the original prompt (the task context is already in that chat).
        val approval = approvalResumeId?.let { id ->
            runCatching { cronApprovalDao.getById(id) }.onFailure { Log.w(TAG, "resume: approval read failed", it) }.getOrNull()
        }
        val resume = approval?.takeIf { it.status == "approved" }
        if (approvalResumeId != null && resume == null) {
            return Triple("failed", "approval_resume_not_found", null)
        }
        // The Daily brief keeps one chat: each morning's brief lands under yesterday's.
        val briefChat = if (resume == null && isDailyBriefJob(job)) briefChatToReuse(job, assistantUuid) else null
        val conv = if (resume != null) {
            val convUuid = runCatching { Uuid.parse(resume.conversationId) }.onFailure { me.rerere.rikkahub.data.ai.tools.logReadbackFailure(it) }.getOrNull()
                ?: return Triple("failed", "resume_bad_conversation", null)
            if (!conversationRepo.existsConversationById(convUuid)) {
                return Triple("failed", "resume_conversation_missing", null)
            }
            HeadlessConversations.grantTool(convUuid, resume.toolName, resume.argsJson)
            Conversation.ofId(id = convUuid, assistantId = assistantUuid)
        } else if (briefChat != null) {
            Conversation.ofId(id = briefChat, assistantId = assistantUuid)
        } else {
            Conversation.ofId(
                id = Uuid.random(),
                assistantId = assistantUuid,
                newConversation = true,
            ).copy(title = "[Scheduled] ${job.name}").also { fresh ->
                conversationRepo.insertConversation(fresh)
            }
        }
        chatService.initializeConversation(conv.id)
        // A reused brief chat already holds earlier runs and the owner's replies: remember what
        // was there, so the retry checks below judge only this run's tools. Unreadable: nothing
        // is excluded, so the whole chat counts (the old, stricter rule). A resumed run keeps
        // the whole chat too: its parked first half is part of the same run.
        val priorMessageIds: Set<Uuid> = if (briefChat != null) {
            runMessages(conv.id)?.mapTo(HashSet()) { it.id }.orEmpty()
        } else {
            emptySet()
        }
        HeadlessConversations.mark(conv.id)
        // The job's pinned approvals: exact calls bound to their arguments, reads by tool name.
        // Any pin seals the run (see ToolApprovalDefaults.allowedInSealedRun).
        var pins = emptyList<me.rerere.rikkahub.data.db.entity.PinnedGrantEntity>()
        sealedRun = grantJobPins(conv.id, job) { validPins(it).also { found -> pins = found } }
        cronReasoningCap(job)?.let { HeadlessConversations.capReasoning(conv.id, it) }
        // An "ask" job needs the refused call so it can park for approval; every other run
        // only sees what it may run, so it stops spending rounds on calls that get blocked.
        if (job.askPolicy != "ask") HeadlessConversations.markUnattendedOnly(conv.id)
        // An LLM cron run is a long background worker; promote it
        // before the network call so Android 12+ does not stop it near the non-foreground
        // ceiling. A refusal is logged and shown to the user (BackgroundRunForeground).
        val promoted = BackgroundRunForeground.promote(
            context = applicationContext,
            worker = this,
            runLabel = job.name,
        )
        // A foreground worker is past WorkManager's ~10-min ceiling: it waits the whole turn.
        val waitMs = TurnBudget.cronLlmWaitMs(promoted)
        try {
            // Only failures recorded from THIS run count (see below).
            val errorMark = chatService.errorCount()
            val resumeText = resume?.let {
                "[Approval granted] The user approved the `${it.toolName}` tool that was " +
                    "blocked earlier. Continue the task: call it now if it is still needed " +
                    "(the approved arguments were: ${it.argsJson.take(300)}), then finish."
            }
            // A Daily brief reusing its chat gets the note too: its model sees only this run's
            // turn onward (fromLastDailyBrief), not yesterday's brief.
            val turn = cronRunMessage(
                // Each exact pinned call word for word, so the model calls it as pinned; a brief
                // with Email pinned is also told to include his unread mail.
                prompt = pinnedRunPrompt(prompt, pins, dailyBrief = isDailyBriefJob(job)),
                previousDelivery = if (resume == null) previousDelivery(job) else null,
                dailyBrief = isDailyBriefJob(job),
                resumeText = resumeText,
            )
            val sentAt = android.os.SystemClock.elapsedRealtime()
            val ticket = chatService.sendMessageForTurn(conv.id, listOf(UIMessagePart.Text(turn.text)), appOrigin = turn.appOrigin)
            // Follow this run's own turn (see awaitOwnTurn). The finish cap is [waitMs]: the
            // user's turn budget (and a wrap-up's minute) when the worker was promoted to a
            // foreground service, else min(turn budget, 9 min) under WorkManager's ~10-min
            // non-foreground ceiling, less the time it waited to start.
            val finishWaitMs = { cronFinishWaitMs(waitMs, promoted, android.os.SystemClock.elapsedRealtime() - sentAt) }
            var waited = awaitOwnTurn(ticket, CRON_TURN_START_WAIT_MS, finishWaitMs)
            // Why it did not start, read before the message is taken back out of the queue.
            val notStarted = if (waited == OwnTurnWait.NOT_STARTED) {
                cronNotStarted(conv.id in chatService.generatingConversationIds(), chatService.queueState(conv.id))
            } else {
                null
            }
            if (waited == OwnTurnWait.NOT_STARTED && !ticket.finished.isCompleted &&
                !chatService.withdrawQueued(conv.id, ticket)
            ) {
                // It left the queue to run just as the wait ran out: follow it after all.
                waited = awaitOwnTurn(ticket, CRON_TURN_START_WAIT_MS, finishWaitMs)
            }
            if (waited == OwnTurnWait.NOT_STARTED) {
                chatService.withdrawQueued(conv.id, ticket)
                val why = notStarted ?: cronNotStarted(false, chatService.queueState(conv.id))
                Log.w(TAG, "runLlm: the turn for ${job.id} never started (${why.note})")
                retryableFailure = why.retryable
                return Triple("failed", why.note, conv.id)
            }
            val completed = waited == OwnTurnWait.FINISHED
            // Full-protocol follow-up (L2-F3): a turn that hit the loop cap completes as
            // "success" - read the marker GenerationLoop stamped so the run row can
            // distinguish a truncated answer from a complete one.
            val stopNote = if (completed) {
                runCatching { chatService.peekConversationState(conv.id) ?: conversationRepo.getConversationById(conv.id) }
                    .onFailure { Log.w(TAG, "runLlm: stop-marker read failed for ${job.id}", it) }
                    .getOrNull()
                    ?.messageNodes
                    ?.flatMap { it.messages }
                    ?.lastOrNull { it.role == MessageRole.ASSISTANT }
                    ?.stopReason
            } else {
                null
            }
            // Companion follow-up: the check-in conversation must read like the companion
            // texting first once the reply lands - strip the machinery prompt from the
            // visible record. Brief round: the Daily brief preset gets the same treatment
            // (it must read as a delivered brief, not as its instruction prompt), while
            // ordinary jobs keep their prompt as the user's own task text - but the
            // `[System]` delivery directive is machinery everywhere and is always removed.
            // Runs before the run finishes so every surface (conversation list, run row,
            // notification deep link) sees the clean shape. Best-effort: a failed strip
            // never fails the run.
            // The strip now runs on every ending (this completed path kept
            // its historic timing - before the run finishes so every surface sees the clean
            // shape; the timeout/failure/cancel paths call the helper themselves).
            if (completed) stripMachineryBestEffort(job, conv.id)

            val result = finishRunLlm(completed, conv.id, waitMs) {
                runCatching { chatService.stopGeneration(conv.id) }
                    .onFailure { Log.w(TAG, "runLlm: stopGeneration failed after timeout for ${job.id}", it) }
            }
            // The timeout is an ending too: strip after the generation has
            // been stopped (stop happens inside finishRunLlm above).
            if (!completed) stripMachineryBestEffort(job, conv.id)
            // A stalled turn that never reached a tool is worth one later retry; so is a Daily
            // brief whose tools only read (see timedOutRunRetryable).
            if (!completed) retryableFailure = timedOutRunRetryable(isDailyBriefJob(job), messagesOfThisRun(runMessages(conv.id), priorMessageIds))
            // A failed generation completes normally; surface the recorded
            // error instead of recording a successful, answer-less run.
            if (completed) {
                chatService.terminalFailureFor(conv.id, errorMark)?.let { failure ->
                    // Same error terminalFailureFor reports; its kind says whether a wait can fix it.
                    val kind = chatService.errors.value.drop(errorMark)
                        .lastOrNull {
                            (it.conversationId == conv.id || it.conversationId == null) &&
                                it.origin != ChatErrorOrigin.WARNING
                        }
                        ?.kind
                    retryableFailure = isRetryableFailureKind(kind) && !toolStartedIn(conv.id, priorMessageIds)
                    return Triple("failed", failure, conv.id)
                }
            }
            // P0.5.2 - a user-stopped turn (stop tile / chat stop) is stamped
            // STOP_REASON_CANCELLED by GenerationLoop; record it as cancelled, never as a
            // successful run with a success notification. Other forced stops keep the
            // historic "success + stopped early" note.
            val stoppedOutcome = classifyStoppedLlmRun(completed, stopNote)
            if (stoppedOutcome != null) {
                Log.w(TAG, "runLlm: turn stopped (${stoppedOutcome.status}) for ${job.id}")
                return Triple(stoppedOutcome.status, stoppedOutcome.note, conv.id)
            }
            return result
        } catch (t: Throwable) {
            // cancel/failure endings strip too; NonCancellable so an
            // already-cancelled coroutine can still complete the DB write.
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                stripMachineryBestEffort(job, conv.id)
            }
            // Full-protocol round - cancellation must unwind, not be reclassified as a
            // failed run (the sibling runners already rethrow).
            if (t is kotlinx.coroutines.CancellationException) {
                // A WM-stopped worker used to leave the model
                // generating (tokens burning): only the timeout path called stopGeneration.
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    runCatching { chatService.stopGeneration(conv.id) }
                        .onFailure { Log.w(TAG, "runLlm: stopGeneration failed on cancel for ${job.id}", it) }
                }
                throw t
            }
            retryableFailure = isRetryableFailureKind(classifyChatError(t)) && !toolStartedIn(conv.id, priorMessageIds)
            return Triple("failed", "${t::class.simpleName}: ${t.message.orEmpty()}", conv.id)
        } finally {
            HeadlessConversations.unmark(conv.id)
        }
    }

    /** Whether any tool of this run started ([priorMessageIds]: the chat before it); an unreadable chat counts as yes. */
    private suspend fun toolStartedIn(convId: Uuid, priorMessageIds: Set<Uuid>): Boolean =
        messagesOfThisRun(runMessages(convId), priorMessageIds)?.let(::anyToolStarted) ?: true

    /** This run's conversation messages, or null when the chat cannot be read. */
    private suspend fun runMessages(convId: Uuid): List<me.rerere.ai.ui.UIMessage>? = try {
        (chatService.peekConversationState(convId) ?: conversationRepo.getConversationById(convId))?.currentMessages
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "retry check: conversation read failed for $convId", e)
        null
    }

    private suspend fun runDirect(job: ScheduledJobEntity): Triple<String, String?, Uuid?> {
        // Replay idempotency is handled centrally in doWork() by shouldSuppressAsReplay
        // (slot-match + 10-minute window, all modes); direct-mode runs have no additional
        // dedupe of their own (this comment used to describe a guard that
        // never existed in this function).
        val actionsJson = job.actionsJson ?: return Triple("failed", "missing_actions_for_direct_mode", null)
        val parsed = DirectModeActionRunner.parse(actionsJson).getOrElse {
            return Triple("failed", "actions_parse:${(it as? DirectModeActionRunner.ParseError)?.code ?: it.message}", null)
        }
        // Tool list scoped to the job's assistant — same path ChatService uses.
        val assistantUuid = runCatching { Uuid.parse(job.assistantId) }.onFailure { me.rerere.rikkahub.data.ai.tools.logReadbackFailure(it) }.getOrNull()
            ?: return Triple("failed", "bad_assistant_id:${job.assistantId}", null)
        val settings = settingsStore.settingsFlowRaw.first()
        val assistant = settings.findAssistantById(assistantUuid)
            ?: return Triple("failed", "assistant_not_found", null)
        // The job's pins: an exact action he pinned, or a pinned read, runs too, and a pinned
        // web_fetch may fill its keys.
        val pins = validPins(job)
        val pinnedCalls = pinnedCallSignatures(pins)
        // Headless context — sub-agent recursion guard fires from this dispatch path so
        // a cron job's direct-mode action sequence cannot itself spawn a sub-agent.
        val tools = localTools.getTools(
            assistant.localTools,
            me.rerere.rikkahub.data.ai.tools.ToolInvocationContext(
                callerAssistantId = assistantUuid.toString(),
                callerConversationId = null,  // direct-mode has no conversation
                isHeadless = true,
                pinnedCalls = pinnedCalls,
            ),
        )
        val seq = directRunner.run(parsed, tools, pinnedCalls = pinnedCalls, pinnedReads = pinnedReadTools(pins))
        directReply = seq.lastText
        return Triple(seq.finalOutcome, seq.errorMessage, null)
    }

    private suspend fun recordRun(
        jobId: String,
        scheduledAtMs: Long,
        outcome: String,
        mode: String,
        convId: Uuid?,
        errorMessage: String?,
    ) {
        // Used for the concurrent_skip early return only. doWork() is already a suspend
        // function on the worker's dispatcher, so this insert runs inline. No runBlocking
        // bridge needed (which would have blocked the worker thread).
        runCatching {
            runRepo.insert(ScheduledJobRunEntity(
                id = Uuid.random().toString(),
                jobId = jobId,
                mode = mode,
                scheduledAtMs = scheduledAtMs,
                startedAtMs = scheduledAtMs,
                finishedAtMs = scheduledAtMs,
                outcome = outcome,
                conversationId = convId?.toString(),
                errorMessage = errorMessage?.take(500),
            ))
        }.onFailure { Log.w(TAG, "recordRun failed", it) }
    }

    /**
     * Live Updates round - the running indicator for this job. Deliberately reuses the
     * failure notification id (jobId.hashCode): success cancels it, failure replaces it
     * with the existing terminal notification, so the job never leaves two chips behind.
     */
    private fun postRunningNotification(jobId: String, jobName: String) {
        val ctx = applicationContext
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(NotificationChannel(
                CHANNEL_ID, "Scheduled jobs", NotificationManager.IMPORTANCE_DEFAULT))
        }
        ctx.sendNotification(CHANNEL_ID, jobId.hashCode()) {
            title = "Scheduled job running"
            content = jobName
            ongoing = true
            onlyAlertOnce = true
            category = NotificationCompat.CATEGORY_PROGRESS
            requestPromotedOngoing = true
            progress = NotificationProgressSpec(percent = null)
        }
    }

    private fun cancelRunningNotification(jobId: String) {
        applicationContext.cancelNotification(jobId.hashCode())
    }

    private fun postFailureNotification(
        jobId: String,
        jobName: String,
        errorMessage: String,
        conversationId: String? = null,
        title: String? = null,
        hideOnLockScreen: Boolean = false,
    ) = postCronFailureNotification(applicationContext, jobId, jobName, errorMessage, conversationId, title, hideOnLockScreen) { id ->
        chatService.conversationPendingIntent(id)
    }

    /**
     * Companion reach-out round - success delivery for a finished job: the result preview
     * and a conversation deep link replace the cancelled running chip in the SAME slot
     * (jobId.hashCode()). Tapping opens the job's conversation; failures keep their own
     * terminal notification, and the two are mutually exclusive so no job leaves two chips.
     */
    private fun postSuccessNotification(
        job: ScheduledJobEntity,
        conversationId: String?,
        snippet: String?,
        hideOnLockScreen: Boolean,
    ) {
        val ctx = applicationContext
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(NotificationChannel(
                CHANNEL_ID, "Scheduled jobs", NotificationManager.IMPORTANCE_DEFAULT))
        }
        val openIntent = conversationId
            ?.let { runCatching { Uuid.parse(it) }.getOrNull() }
            ?.let { id -> runCatching { chatService.conversationPendingIntent(id) }.getOrNull() }
        val replyAction = conversationId
            ?.let { runCatching { Uuid.parse(it) }.getOrNull() }
            ?.let { id ->
                val replyIntent = Intent(ctx, CronReplyReceiver::class.java).apply {
                    putExtra(CronReplyReceiver.EXTRA_CONVERSATION_ID, id.toString())
                    putExtra(CronReplyReceiver.EXTRA_NOTIFICATION_ID, job.id.hashCode())
                }
                // FLAG_MUTABLE is REQUIRED: the system must attach the typed reply text.
                val replyPi = PendingIntent.getBroadcast(
                    ctx,
                    job.id.hashCode(),
                    replyIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
                )
                NotificationCompat.Action.Builder(0, "Reply", replyPi)
                    .addRemoteInput(
                        RemoteInput.Builder(CronReplyReceiver.KEY_REPLY_TEXT)
                            .setLabel("Reply")
                            .build()
                    )
                    .build()
            }
        ctx.sendNotification(CHANNEL_ID, job.id.hashCode()) {
            title = job.name
            content = snippet ?: "Finished"
            useBigTextStyle = true
            autoCancel = true
            contentIntent = openIntent
            if (replyAction != null) actions = listOf(replyAction)
            // No job output on the lock screen when the pref says so.
            if (hideOnLockScreen) {
                publicTitle = ctx.getString(me.rerere.rikkahub.R.string.app_name)
                publicContent = ctx.getString(me.rerere.rikkahub.R.string.notification_locked_hidden)
            }
        }
    }

    companion object {
        const val KEY_JOB_ID = "cron_job_id"
        const val KEY_MANUAL = "cron_job_manual"
        /** He asked for this run himself: it goes ahead even when the job is off. */
        const val KEY_OWNER_ASKED = "cron_job_owner_asked"
        const val KEY_CATCHUP = "cron_job_catchup"
        const val KEY_CATCHUP_SLOT = "cron_job_catchup_slot"
        const val KEY_APPROVAL_RESUME = "cron_job_approval_resume"
        /** The slot a delayed retry repeats; set only on that retry. */
        const val KEY_RETRY_SLOT = "cron_job_retry_slot"
        const val CHANNEL_ID = "rikkahub_cron_jobs"
    }
}

/**
 * A scheduled job's failure notification, with Retry and Pause; a tap opens [conversationId]
 * ([conversationIntent]), else the job list. The worker posts it for a failed fire, and his Deny on
 * a park that refused a read posts it too (CronApprovalReceiver).
 */
internal fun postCronFailureNotification(
    ctx: Context,
    jobId: String,
    jobName: String,
    errorMessage: String,
    conversationId: String? = null,
    title: String? = null,
    hideOnLockScreen: Boolean = false,
    conversationIntent: (Uuid) -> PendingIntent?,
) {
    val nm = ctx.getSystemService(NotificationManager::class.java)
    if (nm.getNotificationChannel(CronJobWorker.CHANNEL_ID) == null) {
        nm.createNotificationChannel(NotificationChannel(
            CronJobWorker.CHANNEL_ID, "Scheduled jobs", NotificationManager.IMPORTANCE_DEFAULT))
    }
    val builder = NotificationCompat.Builder(ctx, CronJobWorker.CHANNEL_ID)
        .setContentTitle(title ?: "Scheduled job failed")
        .setContentText("$jobName: $errorMessage")
        .setStyle(NotificationCompat.BigTextStyle().bigText("$jobName: $errorMessage"))
        .setSmallIcon(android.R.drawable.ic_dialog_info)
        .setAutoCancel(true)
    // The error text stays off the lock screen when asked.
    if (hideOnLockScreen) {
        builder.setPublicVersion(
            NotificationCompat.Builder(ctx, CronJobWorker.CHANNEL_ID)
                .setContentTitle(ctx.getString(me.rerere.rikkahub.R.string.app_name))
                .setContentText(ctx.getString(me.rerere.rikkahub.R.string.notification_locked_hidden))
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .build(),
        )
    }
    // The failure chip acts: Retry re-fires now; Pause disables the
    // job (and cancels its schedule) without opening the app.
    runCatching {
        val retryPi = PendingIntent.getBroadcast(
            ctx,
            jobId.hashCode() + 401_000,
            Intent(ctx, me.rerere.rikkahub.service.ChatNotificationActionReceiver::class.java).apply {
                action = me.rerere.rikkahub.service.ChatNotificationActionReceiver.ACTION_CRON_RETRY
                putExtra(me.rerere.rikkahub.service.ChatNotificationActionReceiver.EXTRA_JOB_ID, jobId)
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val pausePi = PendingIntent.getBroadcast(
            ctx,
            jobId.hashCode() + 402_000,
            Intent(ctx, me.rerere.rikkahub.service.ChatNotificationActionReceiver::class.java).apply {
                action = me.rerere.rikkahub.service.ChatNotificationActionReceiver.ACTION_CRON_PAUSE
                putExtra(me.rerere.rikkahub.service.ChatNotificationActionReceiver.EXTRA_JOB_ID, jobId)
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        builder.addAction(0, ctx.getString(me.rerere.rikkahub.R.string.notif_action_retry), retryPi)
        builder.addAction(0, ctx.getString(me.rerere.rikkahub.R.string.notif_action_pause), pausePi)
    }
    // The failure chip was tap-dead; open the job's diagnostic conversation
    // (mirrors the success path's intent resolution exactly).
    conversationId
        ?.let { runCatching { Uuid.parse(it) }.getOrNull() }
        ?.let { id -> runCatching { conversationIntent(id) }.getOrNull() }
        ?.let { builder.setContentIntent(it) }
    // A direct-mode run has no conversation, so the chip had no content
    // intent at all and a tap did nothing. Fall back to the job list.
    if (conversationId == null) {
        runCatching {
            builder.setContentIntent(
                PendingIntent.getActivity(
                    ctx,
                    jobId.hashCode() + 403_000,
                    Intent(ctx, me.rerere.rikkahub.RouteActivity::class.java).apply {
                        action = me.rerere.rikkahub.ACTION_OPEN_SCHEDULED_JOBS
                    },
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
        }.onFailure { Log.w(TAG, "failure notification: job-list intent failed", it) }
    }
    try {
        // jobId is the job's DB primary key (a stable UUID string), not the
        // user-editable display name: this key is stable across reruns of the same job,
        // and distinct across jobs up to the (negligible, ~2^-32) JVM hashCode
        // collision probability of two UUID strings (this replaced the
        // earlier "can never collide" overclaim).
        NotificationManagerCompat.from(ctx).notify(jobId.hashCode(), builder.build())
    } catch (_: SecurityException) { /* POST_NOTIFICATIONS not granted — fine */ }
}
