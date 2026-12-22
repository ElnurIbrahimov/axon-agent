package me.rerere.rikkahub.videogen

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.coroutines.cancellation.CancellationException
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

private const val TAG = "VideoGenPollWorker"

/** Polls at the quick pace: about the first 40 minutes. */
internal const val VIDEO_FAST_POLLS = 50
internal const val VIDEO_FAST_POLL_SECONDS = 45L
internal const val VIDEO_SLOW_POLL_SECONDS = 15L * 60
internal const val VIDEO_GIVE_UP_MS = 24L * 60 * 60 * 1000

/** When to ask the provider again: every 45 s for the first ~40 minutes, then every 15 minutes, for a day. Null: stop asking. */
internal fun nextVideoPollSeconds(attempt: Int, ageMs: Long): Long? = when {
    ageMs >= VIDEO_GIVE_UP_MS -> null
    attempt < VIDEO_FAST_POLLS -> VIDEO_FAST_POLL_SECONDS
    else -> VIDEO_SLOW_POLL_SECONDS
}

/**
 * Durable driver for one paid video: asks the provider, asks again later while it isn't there
 * ([nextVideoPollSeconds]), downloads and announces it when it is. Resumes across process death.
 *
 * Each poll is a request of its own that chains the next one, with the poll number in its input
 * (WorkManager has no fixed-pace retry: its growing delay is why a poll error never uses it). It
 * needs a network, so a phone that is offline waits and no poll is spent. An error, the vendor's or
 * the app's, is asked about again like a job still running: only a verdict from the provider ends a
 * job before a day has passed.
 */
class VideoGenPollWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params), KoinComponent {

    private val repository: VideoGenRepository by inject()
    private val chatService: me.rerere.rikkahub.service.ChatService by inject()
    private val conversationRepo: me.rerere.rikkahub.data.repository.ConversationRepository by inject()

    override suspend fun doWork(): Result {
        // A poll chain rescheduled across a reboot can start inside
        // the staged-restore window; the repository read must not race the install.
        me.rerere.rikkahub.bootRestoreGate.await()
        val taskId = inputData.getString(KEY_TASK_ID) ?: return Result.failure()
        return when (val outcome = repository.poll(taskId)) {
            is PollOutcome.Running -> {
                // Live Updates round - refresh the progress notification (coalesced in the
                // notifier: only on a percent change or after a 60 s interval).
                VideoGenNotifier.notifyInProgress(applicationContext, repository.get(taskId))
                askAgain(taskId)
            }

            is PollOutcome.Terminal -> {
                notifyTerminal(outcome.row)
                // After the notification: the post may wait minutes for a reply being written.
                postToChat(outcome.row)
                Result.success()
            }

            PollOutcome.NotFound -> Result.success()

            is PollOutcome.Error -> {
                Log.w(TAG, "no answer about video $taskId yet: ${outcome.message}")
                askAgain(taskId)
            }
        }
    }

    /** The video isn't here: chains the next poll, or after a day gives the job up and says so. */
    private suspend fun askAgain(taskId: String): Result {
        val row = repository.get(taskId) ?: return Result.success()
        // A video that is made and only has to be saved is not worth a whole download every 45 s.
        val attempt = inputData.getInt(KEY_ATTEMPT, 0).let { if (row.isMadeButNotSaved) maxOf(it, VIDEO_FAST_POLLS) else it }
        val reopenedAt = inputData.getLong(KEY_REOPENED_AT, 0L)
        val waitSeconds = nextVideoPollSeconds(attempt, System.currentTimeMillis() - maxOf(row.createdAt, reopenedAt))
        if (waitSeconds == null) {
            repository.giveUp(taskId)
            notifyTerminal(repository.get(taskId))
        } else {
            // Made but not saved: he hears why at once (some providers delete it after a day), once a reason.
            if (row.saveProblem != null && !row.notified && VideoGenNotifier.notify(applicationContext, row)) {
                repository.markToldNotSaved(row)
            }
            // Last: it replaces this very request.
            enqueue(applicationContext, taskId, attempt = attempt + 1, initialDelaySeconds = waitSeconds, reopenedAtMs = reopenedAt)
        }
        return Result.success()
    }

    /** A finished video goes into the chat that asked for it (postVideoToChat); a failure there is logged. */
    private suspend fun postToChat(row: me.rerere.rikkahub.data.db.entity.VideoGenTaskEntity) {
        if (row.status != me.rerere.rikkahub.data.db.entity.VideoGenTaskEntity.STATUS_SUCCEEDED) return
        val conversationId = row.conversationId?.let { id ->
            try {
                kotlin.uuid.Uuid.parse(id)
            } catch (bad: IllegalArgumentException) {
                Log.w(TAG, "task ${row.id} names no chat: $id", bad)
                null
            }
        } ?: return
        val file = row.localPath?.let { File(it) }?.takeIf { it.isFile } ?: return
        try {
            postVideoToChat(chatService, conversationRepo, conversationId, row.prompt, file)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "posting the video to its chat failed", e)
        }
    }

    private suspend fun notifyTerminal(row: me.rerere.rikkahub.data.db.entity.VideoGenTaskEntity?) {
        if (row == null || row.notified || !row.isFinished) return
        // Full-protocol round - delivery lives in VideoGenNotifier so the boot resume
        // sweep can re-deliver terminal states skipped while notifications were off.
        // The notified flag is only burned after a successful post.
        if (VideoGenNotifier.notify(applicationContext, row)) {
            repository.markNotified(row.id)
        }
    }

    companion object {
        const val KEY_TASK_ID = "video_gen_task_id"
        internal const val KEY_ATTEMPT = "video_gen_attempt"

        /** When "Check again" opened the job again: its new day of polls is counted from here. */
        internal const val KEY_REOPENED_AT = "video_gen_reopened_at"

        /**
         * Enqueue the poll chain for one task row, in place of the one there is; with [policy] KEEP a
         * chain still alive goes on as it is. A fresh job uses the defaults.
         */
        fun enqueue(
            context: Context,
            localTaskId: String,
            attempt: Int = 0,
            initialDelaySeconds: Long = 0L,
            reopenedAtMs: Long = 0L,
            policy: ExistingWorkPolicy = ExistingWorkPolicy.REPLACE,
        ) {
            val builder = OneTimeWorkRequestBuilder<VideoGenPollWorker>()
                .setInputData(workDataOf(KEY_TASK_ID to localTaskId, KEY_ATTEMPT to attempt, KEY_REOPENED_AT to reopenedAtMs))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .addTag(WORK_TAG)
            if (initialDelaySeconds > 0) {
                builder.setInitialDelay(initialDelaySeconds, TimeUnit.SECONDS)
            }
            WorkManager.getInstance(context).enqueueUniqueWork(workName(localTaskId), policy, builder.build())
        }

        fun workName(localTaskId: String) = "video-gen-poll-$localTaskId"

        internal const val WORK_TAG = "video_gen_poll"
    }
}
