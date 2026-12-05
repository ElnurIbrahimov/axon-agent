package me.rerere.rikkahub.service

import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.ForegroundInfo
import me.rerere.rikkahub.CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID
import me.rerere.rikkahub.R
import me.rerere.rikkahub.utils.sendNotification

/**
 * Promote a long background run (LLM cron job, workflow
 * fire) to a foreground WorkManager worker.
 *
 * Without this the platform stops a non-foreground CoroutineWorker around the 10-minute mark
 * (Android 12+ also refuses starts from the background): the run is cut off mid-generation
 * and the schedule re-arms around a truncated result. Promotion is best-effort: a restricted
 * OEM / exhausted FGS quota must not make the run fail, so a refusal is logged AND surfaced
 * as a visible notification warning instead of silently degrading.
 */
internal object BackgroundRunForeground {

    private const val TAG = "BackgroundRunFgs"
    private const val NOTIFICATION_ID = 2003
    private const val REFUSED_NOTIFICATION_ID = 2004

    /** [workId]: the running work's id, so each run has its own notice (none: the shared one). */
    fun foregroundInfo(context: Context, runLabel: String, workId: java.util.UUID? = null): ForegroundInfo {
        val notificationId = workId?.let(me.rerere.rikkahub.utils.NotificationIds::backgroundRun) ?: NOTIFICATION_ID
        val notification = NotificationCompat.Builder(context, CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.small_icon)
            .setContentTitle(context.getString(R.string.background_run_fgs_title))
            .setContentText(runLabel)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ForegroundInfo(
                notificationId,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            ForegroundInfo(notificationId, notification)
        }
    }

    /** Best-effort promotion. Returns false (never throws) when the platform refuses. */
    suspend fun promote(
        context: Context,
        worker: androidx.work.CoroutineWorker,
        runLabel: String,
    ): Boolean = runCatching {
        worker.setForeground(foregroundInfo(context, runLabel, worker.id))
        true
    }.onFailure { failure ->
        Log.w(TAG, "foreground promotion refused: ${failure.message}", failure)
        runCatching { notifyRefused(context) }
            .onFailure { Log.w(TAG, "could not post FGS-refusal warning", it) }
    }.getOrDefault(false)

    private fun notifyRefused(context: Context) {
        context.sendNotification(
            channelId = CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID,
            notificationId = REFUSED_NOTIFICATION_ID,
        ) {
            title = context.getString(R.string.background_run_fgs_refused_title)
            content = context.getString(R.string.background_run_fgs_refused_message)
            autoCancel = true
            useBigTextStyle = true
        }
    }
}
