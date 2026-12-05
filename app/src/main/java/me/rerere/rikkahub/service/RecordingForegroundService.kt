package me.rerere.rikkahub.service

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
import me.rerere.rikkahub.R
import me.rerere.rikkahub.RouteActivity

/**
 * Keeps record_audio's microphone live when he locks the phone or switches apps: a foreground
 * service of type `microphone`. Android gives the mic to such a service only when it was started
 * while Axon had a visible screen ("you must call Context.startForegroundService() ... while your
 * app has a visible activity",
 * developer.android.com/develop/background-work/services/fgs/restrictions-bg-start#wiu-restrictions),
 * so record_audio starts it only then and refuses a background start (MicRecorderTool).
 *
 * It is started with a plain startService and promotes itself with startForeground. A service
 * started with startForegroundService owes Android a startForeground, and Android crashes the app
 * ("Context.startForegroundService() did not then call Service.startForeground()") if it is stopped
 * first or its startForeground is refused; a plainly started one owes nothing, so an early stop or
 * a refused promotion only ends it. record_audio waits for [awaitForeground] before it records.
 */
class RecordingForegroundService : Service() {

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.recording_fgs_title))
            .setContentText(getString(R.string.recording_fgs_text))
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(
                PendingIntent.getActivity(
                    this,
                    0,
                    Intent(this, RouteActivity::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                ),
            )
            .build()
        try {
            // The typed overload and the microphone type exist from API 30.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            readiness.markReady()
        } catch (refused: RuntimeException) {
            // SecurityException / ForegroundServiceStartNotAllowedException: Axon went to the background
            // first. Started plainly, the service may stop here without crashing the app.
            Log.w(TAG, "microphone service refused", refused)
            readiness.markUnavailable()
            stopSelf()
        }
        return START_NOT_STICKY
    }

    companion object {
        private const val TAG = "RecordingFgs"
        const val CHANNEL_ID = "axon_recording"
        const val NOTIFICATION_ID = 70_223

        /** Whether the service reached the foreground (its notification is up). */
        private val readiness = ForegroundServiceReadiness()

        /**
         * The recordings holding the service: two chats can record at once, and the first to finish
         * used to stop it under the other. Each [start] holds it until its own [stop].
         */
        private var holders = 0
        private val holdersLock = Any()

        /**
         * Starts the service (a plain start, see the class note), or joins the one already started
         * for another recording; false when Android refused it. Every call is paired with a [stop].
         */
        fun start(context: Context): Boolean {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, context.getString(R.string.recording_fgs_channel), NotificationManager.IMPORTANCE_LOW),
                )
            }
            // The count and the real start (or the real stop in [stop]) are one step: a start that
            // came while the last stop was still running started first and was then stopped by it.
            synchronized(holdersLock) {
                if (holders++ > 0) return true
                readiness.requestStart()
                return try {
                    context.startService(Intent(context, RecordingForegroundService::class.java))
                    true
                } catch (refused: RuntimeException) {
                    // IllegalStateException (a background app may not start services) or SecurityException.
                    Log.w(TAG, "microphone service start refused", refused)
                    readiness.markUnavailable()
                    false
                }
            }
        }

        /** True once the started service is in the foreground; false when it was refused or [timeoutMs] passed. */
        suspend fun awaitForeground(timeoutMs: Long): Boolean = readiness.awaitReady(timeoutMs)

        /** Lets go of one [start]; the last one takes the service and its notification down. */
        fun stop(context: Context) {
            synchronized(holdersLock) {
                if (holders == 0) return
                if (--holders > 0) return
                readiness.requestStop()
                context.stopService(Intent(context, RecordingForegroundService::class.java))
            }
        }
    }
}
