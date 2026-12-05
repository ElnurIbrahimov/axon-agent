package me.rerere.rikkahub.videogen

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.coroutines.cancellation.CancellationException
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/**
 * Durable driver for one video generation task: query the provider, reschedule while it
 * runs, download + notify on a terminal state. Resumes across process death.
 *
 * The retry budget is bounded AND the cadence is flat:
 * WorkManager has no FIXED backoff policy (LINEAR/EXPONENTIAL both grow with the attempt
 * count - the old LINEAR 30 s schedule stretched late polls to 5+ minutes, so a task that
 * had already finished could sit undetected for ~2.5 min). The Running path therefore
 * self-chains a fresh one-shot with an explicit 45 s initial delay and carries the attempt
 * counter in inputData; MAX_ATTEMPTS = 50 caps the chain at ~37.5 min (~40 min wall-clock).
 * Genuine transport errors still use Result.retry() with the short linear backoff above.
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
        // The attempt budget travels in inputData because each poll is a
        // fresh chained request (see the class KDoc); runAttemptCount still covers the
        // error-retry path within one request.
        val chainedAttempt = inputData.getInt(KEY_ATTEMPT, 0)
        val totalAttempt = chainedAttempt + runAttemptCount
        val outcome = try {
            repository.poll(taskId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return retryOrGiveUp(taskId, totalAttempt, e.message ?: "poll failed")
        }
        return when (outcome) {
            is PollOutcome.Running -> {
                // Live Updates round - refresh the progress notification (coalesced in the
                // notifier: only on a percent change or after a 60 s interval).
                VideoGenNotifier.notifyInProgress(applicationContext, repository.get(taskId))
                if (totalAttempt + 1 >= MAX_ATTEMPTS) {
                    repository.markFailed(taskId, "Timed out waiting for the provider")
                    notifyTerminal(repository.get(taskId))
                    Result.success()
                } else {
                    enqueue(
                        applicationContext,
                        taskId,
                        attempt = totalAttempt + 1,
                        initialDelaySeconds = POLL_INTERVAL_SECONDS,
                    )
                    Result.success()
                }
            }

            is PollOutcome.Terminal -> {
                notifyTerminal(outcome.row)
                // After the notification: the post may wait minutes for a reply being written.
                postToChat(outcome.row)
                Result.success()
            }

            PollOutcome.NotFound -> Result.success()

            is PollOutcome.Error -> retryOrGiveUp(taskId, totalAttempt, outcome.message)
        }
    }

    private suspend fun retryOrGiveUp(taskId: String, totalAttempt: Int, message: String): Result {
        return if (totalAttempt + 1 >= MAX_ATTEMPTS) {
            repository.markFailed(taskId, message)
            notifyTerminal(repository.get(taskId))
            Result.success()
        } else {
            Result.retry()
        }
    }

    /** A finished video goes into the chat that asked for it (postVideoToChat); a failure there is logged. */
    private suspend fun postToChat(row: me.rerere.rikkahub.data.db.entity.VideoGenTaskEntity) {
        if (row.status != me.rerere.rikkahub.data.db.entity.VideoGenTaskEntity.STATUS_SUCCEEDED) return
        val conversationId = row.conversationId?.let { id ->
            try {
                kotlin.uuid.Uuid.parse(id)
            } catch (bad: IllegalArgumentException) {
                android.util.Log.w("VideoGenPollWorker", "task ${row.id} names no chat: $id", bad)
                null
            }
        } ?: return
        val file = row.localPath?.let { File(it) }?.takeIf { it.isFile } ?: return
        try {
            postVideoToChat(chatService, conversationRepo, conversationId, row.prompt, file)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("VideoGenPollWorker", "posting the video to its chat failed", e)
        }
    }

    private suspend fun notifyTerminal(row: me.rerere.rikkahub.data.db.entity.VideoGenTaskEntity?) {
        if (row == null || row.notified) return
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

        /**
         * Bounded budget (see the class KDoc): 50 polls
         * x flat 45 s = ~37.5 min of waiting, ~40 min wall-clock with the polls themselves.
         * Internal so the budget arithmetic is pinned by VideoGenPollBoundsTest.
         */
        internal const val MAX_ATTEMPTS = 50

        /** Flat poll cadence for the self-chained scheduling (M06). */
        internal const val POLL_INTERVAL_SECONDS = 45L

        /**
         * Enqueue (or replace) the poll chain for one task row. [attempt] and
         * [initialDelaySeconds] are used by the Running path's self-chaining; fresh
         * enqueues use the defaults.
         */
        fun enqueue(
            context: Context,
            localTaskId: String,
            attempt: Int = 0,
            initialDelaySeconds: Long = 0L,
        ) {
            val builder = OneTimeWorkRequestBuilder<VideoGenPollWorker>()
                .setInputData(workDataOf(KEY_TASK_ID to localTaskId, KEY_ATTEMPT to attempt))
                .setBackoffCriteria(BackoffPolicy.LINEAR, 15, TimeUnit.SECONDS)
                .addTag(WORK_TAG)
            if (initialDelaySeconds > 0) {
                builder.setInitialDelay(initialDelaySeconds, TimeUnit.SECONDS)
            }
            val request = builder.build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork(workName(localTaskId), androidx.work.ExistingWorkPolicy.REPLACE, request)
        }

        fun workName(localTaskId: String) = "video-gen-poll-$localTaskId"

        internal const val WORK_TAG = "video_gen_poll"
    }
}
