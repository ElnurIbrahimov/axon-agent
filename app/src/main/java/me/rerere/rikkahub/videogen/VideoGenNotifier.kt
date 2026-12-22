package me.rerere.rikkahub.videogen

import android.app.PendingIntent
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.net.toUri
import me.rerere.rikkahub.R
import me.rerere.rikkahub.RouteActivity
import me.rerere.rikkahub.data.db.entity.VideoGenTaskEntity
import me.rerere.rikkahub.service.ChatNotificationActionReceiver
import java.io.File

const val VIDEO_GEN_NOTIFICATION_CHANNEL_ID = "video_generation"

/**
 * Full-protocol round - terminal video notifications, extracted from VideoGenPollWorker so
 * both the worker and the boot resume sweep can deliver them. Previously the worker skipped
 * posting while notifications were disabled without burning the notified flag ("can still
 * surface later" per its comment) - but nothing ever re-scanned, so the notification was
 * dropped forever. The sweep re-scans; the caller burns the flag only when [notify] returns
 * true, so re-enabling notifications makes the next sweep deliver.
 */
/** Provider progress as a 0..100 percent; null = unknown (render indeterminate). */
internal fun clampedVideoPercent(raw: Int?): Int? = raw?.coerceIn(0, 100)

internal object VideoGenNotifier {

    /** Poll coalescing: the worker re-posts per poll;
     *  only post when the percent changed or the interval elapsed. */
    private const val IN_PROGRESS_MIN_REPOST_MS = 60_000L
    private val lastProgressByTask = java.util.concurrent.ConcurrentHashMap<String, Pair<Int?, Long>>()

    /**
     * Posts row's terminal notification, or for a job still open why its finished video could not be
     * saved ([saveProblem]); true only when it was actually delivered.
     *
     * @SuppressLint: the call is guarded by areNotificationsEnabled(); on
     * API 33+ a missing POST_NOTIFICATIONS makes the OS drop the post, it cannot throw.
     */
    @SuppressLint("MissingPermission")
    fun notify(context: Context, row: VideoGenTaskEntity): Boolean {
        lastProgressByTask.remove(row.id)
        // With notifications disabled there is nothing to deliver; don't
        // burn the notified flag, so the terminal state can still surface later.
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
        ensureChannel(context)
        val succeeded = row.status == VideoGenTaskEntity.STATUS_SUCCEEDED
        val promptSnippet = row.prompt.take(80)
        // Made at the provider but not on the phone: its own copy opens with a tap.
        val videoLink = if (row.isMadeButNotSaved) openLinkIntent(context, row) else null
        val problem = if (row.isMadeButNotSaved) {
            listOfNotNull(
                row.saveProblem?.let { context.getString(R.string.video_gen_notice_not_saved, it) }
                    ?: context.getString(R.string.video_gen_notice_never_saved),
                context.getString(R.string.video_gen_notice_tap_link).takeIf { videoLink != null },
            ).joinToString(" ")
        } else {
            row.error ?: "Unknown error"
        }
        val notification = NotificationCompat.Builder(context, VIDEO_GEN_NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_lucide_camera)
            .setContentTitle(
                when {
                    succeeded -> "Video ready"
                    row.isMadeButNotSaved -> context.getString(R.string.video_gen_notice_not_saved_title)
                    row.isGivenUp -> context.getString(R.string.video_gen_notice_no_answer_title)
                    else -> "Video generation failed"
                }
            )
            .setContentText(
                if (succeeded) promptSnippet
                else problem.take(120)
            )
            .setStyle(
                NotificationCompat.BigTextStyle().bigText(
                    if (succeeded) "Generated video saved to the gallery.\n$promptSnippet"
                    else problem
                )
            )
            .setAutoCancel(true)
            .setContentIntent((if (succeeded) playVideoIntent(context, row) else videoLink) ?: openAppIntent(context, row.id))
            .apply {
                if (row.isGivenUp) {
                    addAction(0, context.getString(R.string.video_gen_notice_check_again), checkAgainIntent(context, row.id))
                }
            }
            .build()
        NotificationManagerCompat.from(context).notify(
            NOTIFICATION_ID_BASE + row.id.hashCode(),
            notification,
        )
        return true
    }

    /**
     * Live Updates round - refreshed on every poll while the provider is still generating.
     * Uses the terminal notification id so completion replaces it in place; a determinate
     * bar when the provider reports a percent, indeterminate otherwise. Shows on the Now
     * Bar / lock screen via the promoted-ongoing + ProgressStyle path on One UI 8.
     */
    fun notifyInProgress(context: Context, row: VideoGenTaskEntity?) {
        // Once the video is made, "Generating video..." would be wrong, and would hide why it is not here.
        if (row == null || row.notified || row.isFinished || row.isMadeButNotSaved) return
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return
        val percent = clampedVideoPercent(row.progress)
        val nowMs = System.currentTimeMillis()
        val last = lastProgressByTask[row.id]
        if (last != null && last.first == percent && nowMs - last.second < IN_PROGRESS_MIN_REPOST_MS) return
        lastProgressByTask[row.id] = percent to nowMs
        ensureChannel(context)
        val builder = NotificationCompat.Builder(context, VIDEO_GEN_NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_lucide_camera)
            .setContentTitle("Generating video...")
            .setContentText(row.prompt.take(80))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setContentIntent(openAppIntent(context, row.id))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            builder.setRequestPromotedOngoing(true)
        }
        if (Build.VERSION.SDK_INT >= 36) {
            val style = NotificationCompat.ProgressStyle()
            val percent = clampedVideoPercent(row.progress)
            if (percent != null) {
                style.setProgress(percent)
            } else {
                style.setProgressIndeterminate(true)
            }
            builder.setStyle(style)
        }
        try {
            NotificationManagerCompat.from(context).notify(
                NOTIFICATION_ID_BASE + row.id.hashCode(),
                builder.build(),
            )
        } catch (_: SecurityException) {
            // POST_NOTIFICATIONS not granted - progress updates are best-effort.
        }
    }

    /** Takes [taskId]'s notice away (its job is gone). */
    fun cancel(context: Context, taskId: String) {
        NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID_BASE + taskId.hashCode())
    }

    /** The provider's own link to a video that was made but could not be saved here; null when none is known. */
    private fun openLinkIntent(context: Context, row: VideoGenTaskEntity): PendingIntent? {
        val url = row.outputUrl?.takeIf { it.startsWith("https://") } ?: return null
        return PendingIntent.getActivity(
            context,
            row.id.hashCode(),
            Intent(Intent.ACTION_VIEW, url.toUri()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun checkAgainIntent(context: Context, taskId: String): PendingIntent = PendingIntent.getBroadcast(
        context,
        taskId.hashCode(),
        Intent(context, ChatNotificationActionReceiver::class.java)
            .setAction(ChatNotificationActionReceiver.ACTION_VIDEO_CHECK_AGAIN)
            .putExtra(ChatNotificationActionReceiver.EXTRA_VIDEO_TASK_ID, taskId),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    /** "Video ready" plays the downloaded file itself; null when it isn't on disk (the app opens instead). */
    private fun playVideoIntent(context: Context, row: VideoGenTaskEntity): PendingIntent? {
        val file = row.localPath?.let(::File)?.takeIf { it.isFile } ?: return null
        val intent = me.rerere.rikkahub.data.ai.media.MediaExport.viewIntent(context, file, "video/mp4")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return PendingIntent.getActivity(
            context,
            row.id.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun openAppIntent(context: Context, taskId: String): PendingIntent {
        val intent = Intent(context, RouteActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            context,
            taskId.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun ensureChannel(context: Context) {
        val manager = NotificationManagerCompat.from(context)
        if (manager.getNotificationChannel(VIDEO_GEN_NOTIFICATION_CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannelCompat
                    .Builder(VIDEO_GEN_NOTIFICATION_CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_DEFAULT)
                    .setName("Video generation")
                    .build()
            )
        }
    }

    private const val NOTIFICATION_ID_BASE = 730_000
}
