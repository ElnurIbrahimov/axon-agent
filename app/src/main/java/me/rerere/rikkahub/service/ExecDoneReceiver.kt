package me.rerere.rikkahub.service

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.RouteActivity
import me.rerere.rikkahub.data.ai.exec.ExecJob
import me.rerere.rikkahub.data.ai.exec.ExecJobs
import me.rerere.rikkahub.data.ai.exec.ExecStatus
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.utils.cancelNotification
import me.rerere.rikkahub.utils.sendNotification
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import kotlin.uuid.Uuid

const val EXEC_JOBS_NOTIFICATION_CHANNEL_ID = "exec_jobs"

/**
 * A detached Termux job ends by broadcasting here (`am broadcast` from the wrapper, see
 * wrapDetachedToLog). Exported because Termux is another app; what makes a broadcast count is
 * the job's one-time token, compared in constant time - an app that knows a job id still cannot
 * mark it finished or fake its exit code. A job that is not running, has no token, or names a
 * different token is ignored.
 */
class ExecDoneReceiver : BroadcastReceiver() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_EXEC_DONE) return
        val jobId = intent.getStringExtra(EXTRA_JOB) ?: return
        val token = intent.getStringExtra(EXTRA_TOKEN) ?: return
        val exit = intent.getIntExtra(EXTRA_EXIT, -1)
        val pending = goAsync()
        scope.launch {
            try {
                val store = ExecJobs.store ?: return@launch
                // The broadcast can start a cold process: read the ledger before judging.
                store.load()
                val job = store.get(jobId) ?: return@launch
                if (!ExecDoneSignal.accepts(job, token)) return@launch
                store.finish(jobId, if (exit == 0) ExecStatus.DONE else ExecStatus.FAILED, exit)
                notifyFinished(context, job, exit)
            } finally {
                pending.finish()
            }
        }
    }

    private fun notifyFinished(context: Context, job: ExecJob, exit: Int) {
        val notificationId = ExecDoneSignal.notificationId(job.id)
        val conversationId = job.conversationId
        val open = conversationId?.let {
            PendingIntent.getActivity(
                context,
                notificationId,
                Intent(context, RouteActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    putExtra("conversationId", it)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
        val continueAction = conversationId?.let {
            val pi = PendingIntent.getBroadcast(
                context,
                notificationId,
                Intent(context, ExecContinueReceiver::class.java).apply {
                    putExtra(ExecContinueReceiver.EXTRA_CONVERSATION_ID, it)
                    putExtra(ExecContinueReceiver.EXTRA_JOB, job.id)
                    putExtra(ExecContinueReceiver.EXTRA_EXIT, exit)
                    putExtra(ExecContinueReceiver.EXTRA_NOTIFICATION_ID, notificationId)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            NotificationCompat.Action.Builder(0, context.getString(R.string.exec_job_continue), pi).build()
        }
        context.sendNotification(EXEC_JOBS_NOTIFICATION_CHANNEL_ID, notificationId) {
            title = if (exit == 0) {
                context.getString(R.string.exec_job_done_title)
            } else {
                context.getString(R.string.exec_job_failed_title, exit)
            }
            content = job.command.take(120)
            autoCancel = true
            contentIntent = open
            actions = listOfNotNull(continueAction)
        }
    }

    companion object {
        const val ACTION_EXEC_DONE = "me.rerere.rikkahub.action.EXEC_DONE"
        const val EXTRA_JOB = "job"
        const val EXTRA_TOKEN = "token"
        const val EXTRA_EXIT = "exit"
    }
}

/** Pure parts of the finish signal, unit-tested. */
internal object ExecDoneSignal {
    /** A finish counts only for a running job, with its own token. Constant-time compare. */
    fun accepts(job: ExecJob, token: String): Boolean {
        val expected = job.doneToken ?: return false
        if (job.status != ExecStatus.RUNNING) return false
        return MessageDigest.isEqual(expected.toByteArray(), token.toByteArray())
    }

    fun newToken(): String = Uuid.random().toHexString()

    fun notificationId(jobId: String): Int = ("exec:" + jobId).hashCode()

    /**
     * The line a detached job's wrapper runs after the command: signal this app's receiver with
     * the job id, its token and the exit status. Termux ships `am`; its output goes nowhere so a
     * missing `am` costs nothing but the notification.
     */
    fun broadcastLine(packageName: String, jobId: String, token: String): String =
        "am broadcast --user 0 -n $packageName/${ExecDoneReceiver::class.java.name} " +
            "-a ${ExecDoneReceiver.ACTION_EXEC_DONE} --es ${ExecDoneReceiver.EXTRA_JOB} $jobId " +
            "--es ${ExecDoneReceiver.EXTRA_TOKEN} $token --ei ${ExecDoneReceiver.EXTRA_EXIT} \$ec >/dev/null 2>&1"
}

/**
 * The finish notification's Continue button: tells the assistant in that chat the job ended, so
 * it reads the output and carries on. Explicit PendingIntent target only; not exported.
 */
class ExecContinueReceiver : BroadcastReceiver(), KoinComponent {

    private val chatService: ChatService by inject()
    private val conversationRepo: ConversationRepository by inject()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onReceive(context: Context, intent: Intent) {
        val conversationId = intent.getStringExtra(EXTRA_CONVERSATION_ID)
            ?.let { runCatching { Uuid.parse(it) }.getOrNull() } ?: return
        val jobId = intent.getStringExtra(EXTRA_JOB) ?: return
        val exit = intent.getIntExtra(EXTRA_EXIT, -1)
        if (intent.hasExtra(EXTRA_NOTIFICATION_ID)) {
            context.cancelNotification(intent.getIntExtra(EXTRA_NOTIFICATION_ID, 0))
        }
        val text = context.getString(R.string.exec_job_continue_message, jobId, exit)
        val pending = goAsync()
        scope.launch {
            try {
                if (conversationRepo.existsConversationById(conversationId)) {
                    // He tapped Continue: his own go-ahead, so it clears a web turn's mark.
                    chatService.sendMessage(conversationId, listOf(UIMessagePart.Text(text)), appOrigin = AppOrigin.TERMUX, ownerTyped = true)
                }
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val EXTRA_CONVERSATION_ID = "exec_continue_conversation_id"
        const val EXTRA_JOB = "exec_continue_job"
        const val EXTRA_EXIT = "exec_continue_exit"
        const val EXTRA_NOTIFICATION_ID = "exec_continue_notification_id"
    }
}
