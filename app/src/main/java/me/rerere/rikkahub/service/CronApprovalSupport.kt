package me.rerere.rikkahub.service

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.DenialSource
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.effectiveSource
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import me.rerere.rikkahub.data.db.dao.CronApprovalDao
import me.rerere.rikkahub.data.db.entity.CronApprovalEntity
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.utils.cancelNotification
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/**
 * Helpers for parked cron approvals.
 *
 * A scheduled LLM run that hits a headless-blocked tool (NO_ALWAYS_ALLOW / the
 * unattended-forbidden tier) is refused by the generation loop with a marked envelope.
 * When the job's ask_policy is "ask" the run parks as awaiting_approval instead of
 * presenting the refusal as a flat failure: an approval row is filed, a notification
 * with Approve/Deny is posted, and approving resumes the run once with a one-conversation
 * grant for exactly that tool (see [HeadlessConversations.grantTool]).
 */
internal const val HEADLESS_BLOCK_MARKER = "cannot run in an unattended run"

/**
 * How long a parked approval stays answerable. Past this the run
 * it belongs to is stale by definition (the conversation, the tool args and the user's intent
 * all drift), so the row is retired instead of sitting `parked` forever.
 */
internal const val APPROVAL_TTL_MS: Long = 24L * 60L * 60L * 1_000L

/**
 * Retire parked approvals older than [APPROVAL_TTL_MS]. Called from the cron worker's entry so
 * every fire sweeps, which covers both "device was off for a week" and "the user ignored the
 * notification".
 *
 * The run row is closed too. Expiring only the approval left the run at
 * `awaiting_approval` with finishedAtMs set: the stranded-run sweep looks for unfinished rows so
 * it never matched, the UI showed "waiting for approval" indefinitely, and boot recovery later
 * relabelled the row `process_lost` - blaming the process for a decision nobody made.
 */
internal suspend fun expireStaleApprovals(
    dao: CronApprovalDao,
    nowMs: Long = System.currentTimeMillis(),
    ttlMs: Long = APPROVAL_TTL_MS,
    /** Closes the run row the expired approval belonged to; no-op when the caller has no repo. */
    onRunExpired: suspend (runId: String) -> Unit = {},
): Int {
    val cutoff = nowMs - ttlMs
    val stale = runCatching { dao.parkedBefore(cutoff) }.getOrDefault(emptyList())
    val expired = dao.expireParkedBefore(cutoffMs = cutoff, resolvedAtMs = nowMs)
    stale.forEach { approval ->
        approval.runId?.let { runId ->
            runCatching { onRunExpired(runId) }
                .onFailure { android.util.Log.w("CronApprovalSupport", "could not close run $runId", it) }
        }
    }
    return expired
}

/**
 * Closes the run row behind an expired approval ([ScheduledJobRunDao.expireAwaitingApproval]). A
 * parked row that names a read refused as not present keeps it and ends failed, so [notifyFailed]
 * (the failure notification) tells him the job needs a read pin; any other ends approval_expired.
 * The closed row, or null when it was no longer waiting.
 */
internal suspend fun closeExpiredRun(
    runs: me.rerere.rikkahub.data.repository.ScheduledJobRunRepository,
    runId: String,
    nowMs: Long,
    notifyFailed: suspend (me.rerere.rikkahub.data.db.entity.ScheduledJobRunEntity) -> Unit,
): me.rerere.rikkahub.data.db.entity.ScheduledJobRunEntity? = closeParkedRun(runs, runId, nowMs, denied = false, notifyFailed)

/** [closeExpiredRun] for an expiry, or for his Deny ([denied]): the same close, its own words. */
private suspend fun closeParkedRun(
    runs: me.rerere.rikkahub.data.repository.ScheduledJobRunRepository,
    runId: String,
    nowMs: Long,
    denied: Boolean,
    notifyFailed: suspend (me.rerere.rikkahub.data.db.entity.ScheduledJobRunEntity) -> Unit,
): me.rerere.rikkahub.data.db.entity.ScheduledJobRunEntity? {
    val closed = if (denied) runs.denyAwaitingApproval(runId, nowMs) else runs.expireAwaitingApproval(runId, nowMs)
    if (closed == 0) return null
    val row = runs.getById(runId) ?: return null
    if (row.outcome == "failed") notifyFailed(row)
    return row
}

/**
 * The cron worker's sweep for one expired park ([expireStaleApprovals]'s callback): the run row
 * ([closeExpiredRun]) and the ledger row the park opened. The sweep only knows the run id; the
 * ledger row is keyed "jobId:scheduledAtMs", so the fire's slot is read first. A run closed failed
 * (it refused a read) closes its ledger row failed with that read; any other, cancelled.
 */
internal suspend fun closeExpiredPark(
    runs: me.rerere.rikkahub.data.repository.ScheduledJobRunRepository,
    ledger: me.rerere.rikkahub.data.agentrun.AgentRunRepository,
    runId: String,
    nowMs: Long,
    notifyFailed: suspend (me.rerere.rikkahub.data.db.entity.ScheduledJobRunEntity) -> Unit,
) = closePark(runs, ledger, runId, nowMs, denied = false, notifyFailed)

/**
 * His Deny on a parked run: the run row and its ledger row close the way an expiry closes them
 * ([closeExpiredPark]), instead of staying awaiting_approval. A park that refused a read as not
 * present ends failed and [notifyFailed] posts the notice naming the read pin it needs; any other
 * ends approval_denied (its ledger row cancelled).
 */
internal suspend fun closeDeniedPark(
    runs: me.rerere.rikkahub.data.repository.ScheduledJobRunRepository,
    ledger: me.rerere.rikkahub.data.agentrun.AgentRunRepository,
    runId: String,
    nowMs: Long,
    notifyFailed: suspend (me.rerere.rikkahub.data.db.entity.ScheduledJobRunEntity) -> Unit,
) = closePark(runs, ledger, runId, nowMs, denied = true, notifyFailed)

private suspend fun closePark(
    runs: me.rerere.rikkahub.data.repository.ScheduledJobRunRepository,
    ledger: me.rerere.rikkahub.data.agentrun.AgentRunRepository,
    runId: String,
    nowMs: Long,
    denied: Boolean,
    notifyFailed: suspend (me.rerere.rikkahub.data.db.entity.ScheduledJobRunEntity) -> Unit,
) {
    closeParkedRun(runs, runId, nowMs, denied, notifyFailed)
    val fire = try {
        runs.getById(runId)
    } catch (e: android.database.SQLException) {
        android.util.Log.w("CronApprovalSupport", "expired park: run $runId unreadable; its ledger row stays", e)
        null
    } ?: return
    val failed = fire.outcome == "failed"
    ledger.closeByDomain(
        kind = me.rerere.rikkahub.data.agentrun.AgentRunKind.Cron,
        domainId = "${fire.jobId}:${fire.scheduledAtMs}",
        status = if (failed) me.rerere.rikkahub.data.agentrun.AgentRunStatus.failed else me.rerere.rikkahub.data.agentrun.AgentRunStatus.cancelled,
        lastError = if (failed) fire.errorMessage else if (denied) "approval_denied" else "approval_expired",
    )
}

/**
 * His Approve, once the approved run starts: it is a run of its own, so the parked one's row and
 * ledger row close (approval_granted) instead of reading "waiting for approval" for good. Only while
 * it still waits. The row keeps a read it refused as not present: the approved run reports it
 * ([runRefusedRead]).
 */
internal suspend fun closeApprovedPark(
    approvals: CronApprovalDao,
    runs: me.rerere.rikkahub.data.repository.ScheduledJobRunRepository,
    ledger: me.rerere.rikkahub.data.agentrun.AgentRunRepository,
    approvalId: String,
    nowMs: Long,
) {
    val runId = approvals.getById(approvalId)?.takeIf { it.status == "approved" }?.runId ?: return
    val parked = runs.getById(runId)?.takeIf { it.outcome == "awaiting_approval" } ?: return
    runs.update(
        parked.copy(
            outcome = "approval_granted",
            finishedAtMs = nowMs,
            errorMessage = parked.errorMessage?.replaceFirst("awaiting approval:", "approved:"),
        ),
    )
    ledger.closeByDomain(
        kind = me.rerere.rikkahub.data.agentrun.AgentRunKind.Cron,
        domainId = "${parked.jobId}:${parked.scheduledAtMs}",
        status = me.rerere.rikkahub.data.agentrun.AgentRunStatus.succeeded,
        lastError = "approval_granted",
    )
}

/**
 * The run a parked approval holds: its own [CronApprovalEntity.runId], or for a park filed before
 * approvals carried it, the job's newest run still awaiting approval in the same chat that no other
 * parked approval names ([namedByOtherParks]). Null when there is none.
 */
internal suspend fun parkedRunIdOf(
    approval: CronApprovalEntity,
    runs: me.rerere.rikkahub.data.repository.ScheduledJobRunRepository,
    namedByOtherParks: Set<String> = emptySet(),
): String? = approval.runId ?: runs.getRecent(approval.jobId, LEGACY_PARK_LOOKBACK)
    .filter { it.outcome == "awaiting_approval" && (it.conversationId == null || it.conversationId == approval.conversationId) }
    .filter { it.id !in namedByOtherParks }
    .maxByOrNull { it.startedAtMs }?.id

/** How many of a job's newest runs a park with no runId is looked for in. */
private const val LEGACY_PARK_LOOKBACK = 20

/** A tool call the run refused headlessly. */
internal data class BlockedToolRef(val toolName: String, val argsJson: String)

/**
 * First tool this run refused headlessly, if any. Only the reply to the last user message
 * counts (the job prompt, or the "[Approval granted]" continuation of a resumed run): a
 * resumed transcript still holds the refusal the owner just approved, and reading it again
 * parked every approved run forever.
 */
internal fun blockedToolFromConversation(conversation: Conversation): BlockedToolRef? {
    val messages = conversation.currentMessages
    val lastUser = messages.indexOfLast { it.role == MessageRole.USER }
    for (message in messages.drop(lastUser + 1)) {
        for (part in message.parts) {
            if (part !is UIMessagePart.Tool) continue
            val text = part.output.filterIsInstance<UIMessagePart.Text>().joinToString(" ") { it.text }
            if (text.contains(HEADLESS_BLOCK_MARKER)) {
                return BlockedToolRef(toolName = part.toolName, argsJson = part.input)
            }
        }
    }
    return null
}

/**
 * The first personal read this run refused as not present (a job with no pin for it), in the same
 * window as [blockedToolFromConversation]: the reply to the last user message. Null with none.
 */
internal fun notPresentToolFromConversation(conversation: Conversation): String? {
    val messages = conversation.currentMessages
    val lastUser = messages.indexOfLast { it.role == MessageRole.USER }
    return messages.drop(lastUser + 1)
        .flatMap { it.parts }
        .filterIsInstance<UIMessagePart.Tool>()
        .firstOrNull { part -> (part.approvalState as? ToolApprovalState.Denied)?.effectiveSource == DenialSource.NOT_PRESENT }
        ?.toolName
}

/**
 * The personal read a run refused as not present: its own (this run's window), else the one its
 * parked first half stored on its run row ([carriedError], the error [cronRunEnd] wrote there). A
 * resumed run's window starts at "[Approval granted]", so without the carried one the read refused
 * before the park was never reported.
 */
internal fun runRefusedRead(conversation: Conversation?, carriedError: String?): String? =
    conversation?.let(::notPresentToolFromConversation)
        ?: carriedError?.let { NOT_PRESENT_IN_ERROR.find(it)?.groupValues?.get(1) }

private val NOT_PRESENT_IN_ERROR = Regex("not_present: ([a-z][a-z0-9_]*):")

/**
 * The run row's outcome and error for a finished run: parked on a refused call it asked about
 * (with any read it refused, kept for the resume), or failed on a personal read nobody present
 * asked for, naming the read and the pin it needs (so the failure notification and the auto-pause
 * apply), else as the run ended. A run that ended badly anyway (timed_out, failed) keeps its
 * outcome and error, with the read appended.
 */
internal fun cronRunEnd(outcome: String, errorMessage: String?, parkedTool: String?, refusedRead: String?): Pair<String, String?> {
    val refusal = refusedRead?.let { "not_present: $it: a job reads this only with a read pin (job page › Allowed while you're away)" }
    return when {
        parkedTool != null -> "awaiting_approval" to listOfNotNull("awaiting approval: $parkedTool", refusal).joinToString("; ")
        // The row keeps 500 characters: a long error is cut first, so the read is never lost.
        refusal != null -> (if (outcome == "success") "failed" else outcome) to listOfNotNull(errorMessage?.take(300), refusal).joinToString("; ")
        else -> outcome to errorMessage
    }
}

/**
 * The parked-run notification (Approve / Deny actions).
 *
 * @SuppressLint: the post is wrapped in runCatching and notifications
 * without POST_NOTIFICATIONS are dropped by the OS on API 33+ (no throw), which lint's
 * runCatching-blind check cannot see.
 */
@SuppressLint("MissingPermission")
internal fun postCronApprovalNotification(
    context: Context,
    approvalId: String,
    jobName: String,
    toolName: String,
    argsJson: String = "",
) {
    val nm = context.getSystemService(NotificationManager::class.java)
    if (nm.getNotificationChannel(CronJobWorker.CHANNEL_ID) == null) {
        nm.createNotificationChannel(
            NotificationChannel(CronJobWorker.CHANNEL_ID, "Scheduled jobs", NotificationManager.IMPORTANCE_DEFAULT),
        )
    }
    val approvePi = PendingIntent.getBroadcast(
        context,
        approvalId.hashCode() + 521_000,
        Intent(context, CronApprovalReceiver::class.java).apply {
            action = CronApprovalReceiver.ACTION_APPROVE
            putExtra(CronApprovalReceiver.EXTRA_APPROVAL_ID, approvalId)
        },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
    val denyPi = PendingIntent.getBroadcast(
        context,
        approvalId.hashCode() + 522_000,
        Intent(context, CronApprovalReceiver::class.java).apply {
            action = CronApprovalReceiver.ACTION_DENY
            putExtra(CronApprovalReceiver.EXTRA_APPROVAL_ID, approvalId)
        },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
    // The grant covers exactly these arguments, so the owner must see all of them; a call too long
    // to show whole cannot be approved from here.
    val plan = cronApprovalPlan(argsJson)
    val builder = NotificationCompat.Builder(context, CronJobWorker.CHANNEL_ID)
        .setContentTitle("Scheduled job needs approval")
        .setContentText("$jobName wants to use $toolName, which cannot run unattended")
        .setStyle(
            NotificationCompat.BigTextStyle().bigText(
                "$jobName wants to use $toolName, which cannot run unattended. " +
                    (if (plan.approvable) "Approve to resume the run once, or deny to leave it blocked."
                    else context.getString(me.rerere.rikkahub.R.string.cron_approval_too_long)) +
                    (plan.text.takeIf { it.isNotBlank() }
                        ?.let { "\n\n" + context.getString(me.rerere.rikkahub.R.string.cron_approval_args, it) }
                        .orEmpty()),
            ),
        )
        .setSmallIcon(android.R.drawable.ic_dialog_info)
        .setAutoCancel(true)
    // Android 12+ asks for the unlock before it delivers a lock-screen Approve (see awaitUnlocked).
    if (plan.approvable) {
        builder.addAction(NotificationCompat.Action.Builder(0, "Approve", approvePi).setAuthenticationRequired(true).build())
    }
    builder.addAction(0, "Deny", denyPi)
    // The chip names the job and the (headless-refused) tool; honor the
    // lock-screen redaction pref like every sibling producer. Fail-closed on a read
    // hiccup: the pref defaults to hidden.
    val hideOnLock = runCatching {
        org.koin.java.KoinJavaComponent.getKoin()
            .get<me.rerere.rikkahub.data.datastore.SettingsStore>()
            .settingsFlow.value.displaySetting.hideNotificationContentOnLockScreen
    }.getOrDefault(true)
    if (hideOnLock) {
        builder.setPublicVersion(
            NotificationCompat.Builder(context, CronJobWorker.CHANNEL_ID)
                .setContentTitle(context.getString(me.rerere.rikkahub.R.string.app_name))
                .setContentText(context.getString(me.rerere.rikkahub.R.string.notification_locked_hidden))
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .build(),
        )
    }
    runCatching {
        NotificationManagerCompat.from(context).notify(approvalId.hashCode(), builder.build())
    }
}

/** Approve/Deny taps from the parked-run notification. */
class CronApprovalReceiver : BroadcastReceiver(), KoinComponent {

    private val approvalDao: CronApprovalDao by inject()
    private val scheduler: CronJobScheduler by inject()
    private val runRepo: me.rerere.rikkahub.data.repository.ScheduledJobRunRepository by inject()
    private val agentRunRepo: me.rerere.rikkahub.data.agentrun.AgentRunRepository by inject()
    private val jobRepo: me.rerere.rikkahub.data.repository.ScheduledJobRepository by inject()
    private val settingsStore: me.rerere.rikkahub.data.datastore.SettingsStore by inject()
    private val chatService: ChatService by inject()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @OptIn(ExperimentalUuidApi::class)
    override fun onReceive(context: Context, intent: Intent) {
        val approvalId = intent.getStringExtra(EXTRA_APPROVAL_ID) ?: return
        val approve = intent.action == ACTION_APPROVE
        if (!approve && intent.action != ACTION_DENY) return
        // A glance/pocket tap on the locked shade must not grant a parked
        // tool (the chat approval path already refuses while locked). The parked set is
        // exactly what the headless loop refused, so one tap here would resume a run
        // with a one-conversation grant for eval_javascript / mcp_add / skill_install...
        // Deny grants nothing and goes through; a refused Approve says why.
        val km = context.getSystemService(android.app.KeyguardManager::class.java)
        val pending = goAsync()
        scope.launch {
            try {
                // Android 12+ sends an Approve as the unlock succeeds, a moment before the keyguard
                // is gone: wait that out before refusing.
                if (approve && !awaitUnlocked { km?.isKeyguardLocked == true || km?.isDeviceLocked == true }) {
                    android.util.Log.w("CronApprovalReceiver", "approval tap refused while device is locked")
                    postUnlockToApproveNotice(context, CronJobWorker.CHANNEL_ID)
                    return@launch
                }
                context.cancelNotification(approvalId.hashCode())
                val approval = approvalDao.getById(approvalId) ?: return@launch
                if (approval.status != "parked") return@launch
                approvalDao.setStatus(
                    approvalId,
                    if (approve) "approved" else "denied",
                    System.currentTimeMillis(),
                )
                if (!approve) {
                    // Denied: the run row and its ledger row close the way an expiry closes them, so
                    // the job no longer reads "waiting for approval"; a park that refused a read as
                    // not present ends failed with the notice naming the read pin it needs.
                    // Runs other approvals hold: those still parked, and approved ones whose resume
                    // has not run yet (their run still waits, so parkedRunIdOf would see it).
                    val namedElsewhere = (approvalDao.allParked().first() + approvalDao.approvedForJob(approval.jobId))
                        .filter { it.id != approval.id }
                        .mapNotNullTo(HashSet()) { it.runId }
                    parkedRunIdOf(approval, runRepo, namedElsewhere)?.let { runId ->
                        closeDeniedPark(runRepo, agentRunRepo, runId, System.currentTimeMillis()) { failed ->
                            val job = jobRepo.getById(failed.jobId) ?: return@closeDeniedPark
                            postCronFailureNotification(
                                context.applicationContext,
                                jobId = job.id,
                                jobName = job.name,
                                errorMessage = "failed: ${failed.errorMessage.orEmpty()}",
                                conversationId = failed.conversationId,
                                hideOnLockScreen = settingsStore.settingsFlowRaw.first().displaySetting.hideNotificationContentOnLockScreen,
                            ) { id -> chatService.conversationPendingIntent(id) }
                        }
                    }
                    return@launch
                }
                // Grant the tool for exactly the parked conversation's next run; the run
                // clears it on finish (HeadlessConversations.unmark).
                // Bound to the approved argsJson, so the resumed turn cannot reuse this
                // approval for the same tool with different arguments.
                runCatching { Uuid.parse(approval.conversationId) }.getOrNull()?.let { convId ->
                    HeadlessConversations.grantTool(convId, approval.toolName, approval.argsJson)
                }
                scheduler.triggerApprovalResume(approval.jobId, approvalId)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val ACTION_APPROVE = "me.rerere.rikkahub.action.CRON_APPROVAL_APPROVE"
        const val ACTION_DENY = "me.rerere.rikkahub.action.CRON_APPROVAL_DENY"
        const val EXTRA_APPROVAL_ID = "cron_approval_id"
    }
}

/** What the cron approval notice shows, and whether it may approve: only a call shown whole may. */
internal data class CronApprovalPlan(val text: String, val approvable: Boolean)

/**
 * An expanded notification shows about a dozen lines, whatever its text holds. Only arguments that
 * fit in that are approvable from it; longer, the notice says so and offers no Approve, since a
 * command cut off on screen could hide its end.
 */
internal fun cronApprovalPlan(
    argsJson: String,
    maxChars: Int = CRON_APPROVAL_MAX_CHARS,
    maxLines: Int = CRON_APPROVAL_MAX_LINES,
): CronApprovalPlan {
    val text = cronApprovalArgsSummary(argsJson)
    return if (text.length <= maxChars && text.lines().size <= maxLines) CronApprovalPlan(text, approvable = true)
    else CronApprovalPlan(text.take(maxChars) + "…", approvable = false)
}

internal const val CRON_APPROVAL_MAX_CHARS = 600
internal const val CRON_APPROVAL_MAX_LINES = 10

/**
 * The arguments a parked run would be approved with, for the notification: one `key: value` line
 * each, credential-shaped values masked, hidden characters written out. Never cut here; see
 * [cronApprovalPlan].
 */
internal fun cronApprovalArgsSummary(argsJson: String): String {
    val obj = runCatching { kotlinx.serialization.json.Json.parseToJsonElement(argsJson) as? kotlinx.serialization.json.JsonObject }
        .getOrNull()
    val text = if (obj == null) {
        argsJson.trim()
    } else {
        (me.rerere.rikkahub.utils.SecretRedaction.redact(obj) as kotlinx.serialization.json.JsonObject)
            .entries.joinToString("\n") { (key, value) ->
                val shown = (value as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content ?: value.toString()
                "$key: $shown"
            }
    }
    return me.rerere.rikkahub.data.ai.tools.ShellApprovalText.reveal(text).first
}
