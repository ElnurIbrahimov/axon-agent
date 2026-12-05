package me.rerere.rikkahub.workflow.record

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import me.rerere.rikkahub.R
import me.rerere.rikkahub.RouteActivity
import me.rerere.rikkahub.SCREEN_RECORDER_NOTIFICATION_CHANNEL_ID
import me.rerere.rikkahub.ACTION_OPEN_RECORD_REVIEW

/**
 * 2026-10-10 program Phase 4 - the ongoing notification for a recorder session (the
 * deviation recorded at 5.3). Tapping it stops the recording and lands on the review
 * sheet (via RouteActivity's OPEN_RECORD_REVIEW action + ScreenRecorder.claimReview).
 * Application-context only; every platform call is guarded so a headless/JVM use of
 * ScreenRecorder cannot crash on notification APIs.
 */
internal object RecordNotifier {

    private const val NOTIFICATION_ID = 8691
    private const val UPDATE_EVERY_N_EVENTS = 10

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var lastPostedCount = -1

    fun start(context: Context) {
        appContext = context.applicationContext
        lastPostedCount = -1
        post(count = 0)
    }

    /** Rate-limited progress update (first event + every Nth). */
    fun update(count: Int) {
        if (count <= 1 || count % UPDATE_EVERY_N_EVENTS == 0) {
            post(count)
        }
    }

    fun cancel() {
        val context = appContext ?: return
        runCatching {
            NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID)
        }
        lastPostedCount = -1
    }

    private fun post(count: Int) {
        if (count == lastPostedCount) return
        val context = appContext ?: return
        lastPostedCount = count
        runCatching {
            val tapIntent = Intent(context, RouteActivity::class.java)
                .setAction(ACTION_OPEN_RECORD_REVIEW)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            val contentIntent = PendingIntent.getActivity(
                context,
                0,
                tapIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notification = NotificationCompat
                .Builder(context, SCREEN_RECORDER_NOTIFICATION_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_lucide_scan)
                .setContentTitle(context.getString(R.string.record_notif_title))
                .setContentText(context.getString(R.string.record_notif_text, count))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(contentIntent)
                .build()
            try {
                NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
            } catch (e: SecurityException) {
                // POST_NOTIFICATIONS not granted - the recording itself is unaffected.
            }
        }
    }
}
