package me.rerere.rikkahub.service

import me.rerere.rikkahub.bootRestoreGate
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.RemoteInput
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.commitments.CommitmentStatus
import me.rerere.rikkahub.data.commitments.CommitmentStore
import me.rerere.rikkahub.data.intentions.Intentions
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.ScheduledJobRepository
import me.rerere.rikkahub.utils.cancelNotification
import me.rerere.rikkahub.videogen.VideoGenNotifier
import me.rerere.rikkahub.videogen.VideoGenRepository
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/**
 * Chat notification actions: inline reply from the completion notice and
 * stop from the live-update notice. Mirrors CronReplyReceiver's discipline: validate
 * first, then act; a reply aimed at a deleted conversation is dropped rather than
 * resurrecting it (the persistence layer refuses that by design).
 */
class ChatNotificationActionReceiver : BroadcastReceiver(), KoinComponent {

    private val chatService: ChatService by inject()
    private val conversationRepo: ConversationRepository by inject()
    private val cronScheduler: CronJobScheduler by inject()
    private val scheduledJobs: ScheduledJobRepository by inject()
    private val commitmentStore: CommitmentStore by inject()
    private val intentions: Intentions by inject()
    private val videos: VideoGenRepository by inject()
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO +
            kotlinx.coroutines.CoroutineExceptionHandler { _, e ->
                android.util.Log.e("ChatNotificationAction", "notification action failed", e)
            },
    )

    override fun onReceive(context: Context, intent: Intent) {
        // The commitment nudge and the automation failure chip carry no conversation: their buttons
        // (Done, Snooze, Retry, Pause) used to stop at the conversation check below and do nothing.
        if (!actionNeedsConversation(intent.action)) {
            when (intent.action) {
                ACTION_COMMITMENT_DONE, ACTION_COMMITMENT_SNOOZE -> onCommitmentAction(context, intent)
                ACTION_CRON_RETRY, ACTION_CRON_PAUSE -> onCronAction(intent)
                ACTION_VIDEO_CHECK_AGAIN -> onVideoCheckAgain(context, intent)
            }
            return
        }
        val conversationId = intent.getStringExtra(EXTRA_CONVERSATION_ID)
            ?.let { runCatching { Uuid.parse(it) }.getOrNull() }
            ?: return

        when (intent.action) {
            ACTION_CHAT_REPLY -> {
                val text = sanitizeReplyText(
                    RemoteInput.getResultsFromIntent(intent)?.getCharSequence(KEY_REPLY_TEXT),
                ) ?: return
                // The chip served its purpose the moment the user replies.
                if (intent.hasExtra(EXTRA_NOTIFICATION_ID)) {
                    context.cancelNotification(intent.getIntExtra(EXTRA_NOTIFICATION_ID, 0))
                }
                val pending = goAsync()
                scope.launch {
                    try {
                        // Never touch the DB while a staged restore install is pending.
                        bootRestoreGate.await()
                        if (conversationRepo.existsConversationById(conversationId)) {
                            chatService.sendMessage(conversationId, listOf(UIMessagePart.Text(text)), ownerTyped = true)
                        }
                    } finally {
                        pending.finish()
                    }
                }
            }

            ACTION_CHAT_STOP -> {
                // stopGeneration also cancels the live-update notice (all stop paths share
                // that cleanup), so the ongoing notification disappears with the turn.
                val pending = goAsync()
                scope.launch {
                    try {
                        // Never touch the DB while a staged restore install is pending.
                        bootRestoreGate.await()
                        chatService.stopGeneration(conversationId)
                    } finally {
                        pending.finish()
                    }
                }
            }

            ACTION_TOOL_APPROVE -> {
                // Approve-from-shade is ONE-SHOT only, and refuses while
                // the device is locked: a glance at the lock screen must not grant a tool.
                val keyguard = context.getSystemService(android.app.KeyguardManager::class.java)
                val toolCallId = intent.getStringExtra(EXTRA_TOOL_CALL_ID) ?: return
                val toolName = intent.getStringExtra(EXTRA_TOOL_NAME)
                val pending = goAsync()
                scope.launch {
                    try {
                        // Android 12+ sends it as the unlock succeeds, a moment before the keyguard
                        // is gone: wait that out, then refuse with a notice rather than silently.
                        if (!awaitUnlocked { keyguard?.isKeyguardLocked == true }) {
                            postUnlockToApproveNotice(context, me.rerere.rikkahub.CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID)
                            return@launch
                        }
                        // Never touch the DB while a staged restore install is pending.
                        bootRestoreGate.await()
                        if (!stillWaits(context, conversationId, toolCallId)) return@launch
                        chatService.handleToolApproval(
                            conversationId = conversationId,
                            toolCallId = toolCallId,
                            approved = true,
                            reason = "Approved from notification",
                            scope = ChatService.ApprovalScope.Once,
                            toolName = toolName,
                        )
                    } finally {
                        pending.finish()
                    }
                }
            }

            ACTION_TOOL_DENY -> {
                val toolCallId = intent.getStringExtra(EXTRA_TOOL_CALL_ID) ?: return
                val toolName = intent.getStringExtra(EXTRA_TOOL_NAME)
                val pending = goAsync()
                scope.launch {
                    try {
                        // Never touch the DB while a staged restore install is pending.
                        bootRestoreGate.await()
                        if (!stillWaits(context, conversationId, toolCallId)) return@launch
                        chatService.handleToolApproval(
                            conversationId = conversationId,
                            toolCallId = toolCallId,
                            approved = false,
                            reason = "Denied from notification",
                            scope = ChatService.ApprovalScope.Once,
                            toolName = toolName,
                        )
                    } finally {
                        pending.finish()
                    }
                }
            }
        }
    }

    /**
     * Whether the call still waits for his answer. One answered elsewhere (the app, Telegram, or
     * before a restart) says so and takes its notice away instead of doing nothing.
     */
    private suspend fun stillWaits(context: Context, conversationId: Uuid, toolCallId: String): Boolean {
        if (chatService.isToolApprovalPending(conversationId, toolCallId)) return true
        chatService.cancelToolApprovalNotification(conversationId)
        kotlinx.coroutines.withContext(Dispatchers.Main) {
            android.widget.Toast.makeText(context.applicationContext, me.rerere.rikkahub.R.string.tool_approval_already_handled, android.widget.Toast.LENGTH_SHORT).show()
        }
        return false
    }

    /** The automation failure chip's Retry and Pause (handled before the conversation check). */
    private fun onCronAction(intent: Intent) {
        val jobId = intent.getStringExtra(EXTRA_JOB_ID) ?: return
        val retry = intent.action == ACTION_CRON_RETRY
        val pending = goAsync()
        scope.launch {
            try {
                // Never touch the DB while a staged restore install is pending.
                bootRestoreGate.await()
                if (retry) {
                    cronScheduler.triggerNow(jobId, ownerAsked = true)
                } else {
                    scheduledJobs.getById(jobId)?.let { job ->
                        scheduledJobs.update(job.copy(enabled = false))
                        cronScheduler.cancel(jobId)
                    }
                }
            } finally {
                pending.finish()
            }
        }
    }

    /** "Check again" on a paid video the app stopped asking about (handled before the conversation check). */
    private fun onVideoCheckAgain(context: Context, intent: Intent) {
        val taskId = intent.getStringExtra(EXTRA_VIDEO_TASK_ID) ?: return
        val pending = goAsync()
        scope.launch {
            try {
                // Never touch the DB while a staged restore install is pending.
                bootRestoreGate.await()
                // Opened again, its notice reads "Generating video..."; one whose job is gone goes.
                if (!videos.checkAgain(taskId) && videos.get(taskId) == null) VideoGenNotifier.cancel(context, taskId)
            } finally {
                pending.finish()
            }
        }
    }

    /** The commitment nudge's Done and Snooze (handled before the conversation check). */
    private fun onCommitmentAction(context: Context, intent: Intent) {
        val commitmentId = intent.getStringExtra(EXTRA_COMMITMENT_ID) ?: return
        val done = intent.action == ACTION_COMMITMENT_DONE
        // A to-do's own ring is tagged with its id: answered, it goes (the grouped nudge stays as before).
        intent.getStringExtra(EXTRA_NUDGE_TAG)?.let { tag ->
            androidx.core.app.NotificationManagerCompat.from(context).cancel(tag, COMMITMENT_NUDGE_NOTIFICATION_ID)
        }
        val pending = goAsync()
        scope.launch {
            try {
                // Never touch the DB while a staged restore install is pending.
                bootRestoreGate.await()
                if (done) {
                    // Closing it also finishes its intention cue (CommitmentStore.setStatus).
                    commitmentStore.setStatus(commitmentId, CommitmentStatus.DONE)
                } else {
                    // Three hours out, never into the night (snoozeUntil).
                    commitmentStore.snooze(commitmentId, snoozeUntil(nowMs()))
                    // Answering a nudge puts the promise back in mind (memory plan 2).
                    intentions.noteExposure(commitmentId)
                }
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        /** The time a Snooze is counted from; a test pins it. */
        @Volatile
        internal var nowMs: () -> Long = { System.currentTimeMillis() }

        const val ACTION_CHAT_REPLY = "me.rerere.rikkahub.action.CHAT_REPLY"
        const val ACTION_CHAT_STOP = "me.rerere.rikkahub.action.CHAT_STOP"
        const val ACTION_TOOL_APPROVE = "me.rerere.rikkahub.action.TOOL_APPROVE"
        const val ACTION_TOOL_DENY = "me.rerere.rikkahub.action.TOOL_DENY"
        const val ACTION_CRON_RETRY = "me.rerere.rikkahub.action.CRON_RETRY"
        const val ACTION_CRON_PAUSE = "me.rerere.rikkahub.action.CRON_PAUSE"
        const val ACTION_VIDEO_CHECK_AGAIN = "me.rerere.rikkahub.action.VIDEO_CHECK_AGAIN"
        const val ACTION_COMMITMENT_DONE = "me.rerere.rikkahub.action.COMMITMENT_DONE"
        const val ACTION_COMMITMENT_SNOOZE = "me.rerere.rikkahub.action.COMMITMENT_SNOOZE"
        const val KEY_REPLY_TEXT = "chat_reply_text"
        const val EXTRA_CONVERSATION_ID = "chat_action_conversation_id"
        const val EXTRA_NOTIFICATION_ID = "chat_action_notification_id"
        const val EXTRA_TOOL_CALL_ID = "chat_action_tool_call_id"
        const val EXTRA_TOOL_NAME = "chat_action_tool_name"
        const val EXTRA_JOB_ID = "chat_action_job_id"
        const val EXTRA_COMMITMENT_ID = "chat_action_commitment_id"
        const val EXTRA_NUDGE_TAG = "chat_action_nudge_tag"
        const val EXTRA_VIDEO_TASK_ID = "chat_action_video_task_id"
    }
}

/**
 * Whether a notification action needs a conversation id. Reply, Stop, Approve and Deny act on a
 * chat; the commitment nudge (Done, Snooze), the automation failure chip (Retry, Pause) and the
 * video notice (Check again) carry only their own id and must not stop at the conversation check.
 */
internal fun actionNeedsConversation(action: String?): Boolean = action !in setOf(
    ChatNotificationActionReceiver.ACTION_COMMITMENT_DONE,
    ChatNotificationActionReceiver.ACTION_COMMITMENT_SNOOZE,
    ChatNotificationActionReceiver.ACTION_CRON_RETRY,
    ChatNotificationActionReceiver.ACTION_CRON_PAUSE,
    ChatNotificationActionReceiver.ACTION_VIDEO_CHECK_AGAIN,
)
