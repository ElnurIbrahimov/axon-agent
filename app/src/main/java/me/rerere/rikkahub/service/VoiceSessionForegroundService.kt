package me.rerere.rikkahub.service

import me.rerere.rikkahub.ACTION_VOICE
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import me.rerere.rikkahub.R
import me.rerere.rikkahub.RouteActivity
import me.rerere.rikkahub.utils.cancelNotification

/**
 * Hosts an active voice session so capture + spoken replies survive
 * screen-off and app-switching. Microphone-typed FGS (started while the app is in the
 * foreground, which is the only moment a voice session can begin); the notification
 * carries the live phase, and its tap opens the chat.
 *
 * The service owns no state: [VoiceSessionController] remains the session's brain; this
 * only holds the process priority and the visible chip.
 */
class VoiceSessionForegroundService : Service() {

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = buildNotification(getString(R.string.voice_fgs_text))
        val ok = runCatching {
            // The typed overload and the microphone
            // type both exist from API 30 (R); on 26..29 the two-arg call is the correct
            // form, so the service branches instead of constructing a zero type.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        }.onFailure { Log.w(TAG, "voice FGS startForeground failed", it) }.isSuccess
        running = ok
        if (!ok) stopSelf()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        running = false
        super.onDestroy()
    }

    private fun buildNotification(text: String) = buildVoiceNotification(this, text)

    companion object {
        private const val TAG = "VoiceSessionFgs"
        const val CHANNEL_ID = "rikkahub_voice_session"
        const val NOTIFICATION_ID = 70_222

        /** True while the service is in the foreground holding the mic (record_audio may record under it). */
        @Volatile
        var running = false
            private set

        /** Idempotent; safe from the composable that owns the session lifecycle. */
        fun start(context: Context) {
            val app = context.applicationContext
            val nm = app.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "Voice session", NotificationManager.IMPORTANCE_LOW),
                )
            }
            runCatching { app.startForegroundService(Intent(app, VoiceSessionForegroundService::class.java)) }
                .onFailure { Log.w(TAG, "voice FGS start request failed (backgrounded?)", it) }
        }

        /**
         * Phase label update; best-effort.
         *
         * @SuppressLint: runCatching makes lint's unguarded-post check
         * blind; on API 33+ a missing POST_NOTIFICATIONS makes the OS drop the post,
         * it cannot throw.
         */
        @android.annotation.SuppressLint("MissingPermission")
        fun update(context: Context, text: String) {
            val app = context.applicationContext
            runCatching {
                // Reuse the full builder: the hand-rolled copy here
                // dropped contentIntent, so after the first phase update tapping the
                // notification opened nothing.
                NotificationManagerCompat.from(app).notify(NOTIFICATION_ID, buildVoiceNotification(app, text))
            }
        }

        internal fun buildVoiceNotification(context: Context, text: String) = NotificationCompat.Builder(context, CHANNEL_ID)
            .setContentTitle(context.getString(R.string.voice_fgs_title))
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(
                PendingIntent.getActivity(
                    context,
                    0,
                    // A bare RouteActivity dropped the user at home while a
                    // call was live. ACTION_VOICE reopens the voice session.
                    Intent(context, RouteActivity::class.java).setAction(ACTION_VOICE),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                ),
            )
            .build()

        fun stop(context: Context) {
            val app = context.applicationContext
            runCatching { app.stopService(Intent(app, VoiceSessionForegroundService::class.java)) }
            app.cancelNotification(NOTIFICATION_ID)
        }
    }
}
