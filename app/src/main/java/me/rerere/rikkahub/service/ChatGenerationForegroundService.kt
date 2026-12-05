package me.rerere.rikkahub.service

import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import me.rerere.rikkahub.ACTION_OPEN_RUNS
import me.rerere.rikkahub.CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID
import me.rerere.rikkahub.R
import me.rerere.rikkahub.RouteActivity
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "ChatGenerationFgs"

/**
 * Renewals of the 9-minute wake-lock hold allowed without a fresh start (every model request
 * starts the service again): about an hour, so a generation stuck that long still loses the lock,
 * the backstop the plain 10-minute hold used to be.
 */
internal const val MAX_WAKE_LOCK_RENEWALS = 6

internal fun shouldRenewWakeLock(workRequested: Boolean, renewalsSinceStart: Int): Boolean =
    workRequested && renewalsSinceStart < MAX_WAKE_LOCK_RENEWALS

/**
 * Keeps an interactive generation alive after the UI is backgrounded. It owns no generation
 * state; [ChatService] starts it before a request begins and stops it after the final task ends.
 */
class ChatGenerationForegroundService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null
    private var thermalListener: PowerManager.OnThermalStatusChangedListener? = null
    private var foregroundStarted = false
    private val mainHandler = Handler(Looper.getMainLooper())

    /** Renewals since the last start (main looper only); capped by [MAX_WAKE_LOCK_RENEWALS]. */
    private var renewalsSinceStart = 0

    /**
     * Renews the bounded wake lock while work is requested: the 10-minute hold used to lapse
     * inside a single long tool (deep_research, a sub-agent, a long ssh or termux call), since
     * the lock was re-acquired only at the next model request.
     */
    private val rearm = object : Runnable {
        override fun run() {
            if (!shouldRun.get()) return
            if (!shouldRenewWakeLock(shouldRun.get(), renewalsSinceStart)) {
                Log.w(TAG, "wake lock not renewed: $MAX_WAKE_LOCK_RENEWALS renewals with no new request")
                return
            }
            renewalsSinceStart++
            acquireWakeLock(force = true)
            scheduleRearm()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // A stop request can race a subsequent Send. The shared desired-state flag makes a
        // delayed stale stop a no-op instead of tearing down the foreground service for the
        // newer generation.
        if (!shouldRun.get()) {
            readiness.markUnavailable()
            // Started with startForegroundService() and stopped before this first command: the
            // service must still call startForeground() once, or the system kills the app
            // ("did not call startForeground"). A plain startService() stop may fail it: fine.
            if (!foregroundStarted) startForegroundCompat()
            stopForeground(STOP_FOREGROUND_REMOVE)
            mainHandler.removeCallbacks(rearm)
            releaseWakeLock()
            unregisterThermalListener()
            stopSelfResult(startId)
            return START_NOT_STICKY
        }

        if (!startForegroundCompat()) {
            readiness.markUnavailable()
            stopSelf(startId)
            return START_NOT_STICKY
        }
        // Renew a lock already held: its old timeout must not run on while scheduleRearm pushes the
        // next renewal 9 minutes past this start (up to about 8 minutes without the lock).
        acquireWakeLock(force = true)
        renewalsSinceStart = 0
        scheduleRearm()
        registerThermalListener()
        // Do not let ChatService open the streaming socket until both startForeground() and the
        // partial wake lock are active. Merely calling startForegroundService() does not provide
        // that ordering guarantee when the user presses Home immediately after Send.
        readiness.markReady()
        // An OEM may reclaim the service while the process remains alive. Sticky restart lets it
        // reacquire the foreground notification and wake lock while work is still requested.
        return START_STICKY
    }

    override fun onDestroy() {
        if (shouldRun.get()) readiness.markUnavailable()
        mainHandler.removeCallbacks(rearm)
        unregisterThermalListener()
        releaseWakeLock()
        super.onDestroy()
    }

    private fun startForegroundCompat(): Boolean = try {
        val notificationBuilder = NotificationCompat.Builder(this, CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.small_icon)
            .setContentTitle(getString(R.string.notification_live_update_title))
            .setContentText(getString(R.string.app_name))
            .setContentIntent(buildLaunchPendingIntent())
            .addAction(0, getString(R.string.notification_open_runs), buildRunsPendingIntent())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            notificationBuilder.setRequestPromotedOngoing(true)
        }
        if (Build.VERSION.SDK_INT >= 36) {
            notificationBuilder.setShortCriticalText(
                getString(R.string.notification_live_update_chip_thinking)
            )
        }
        val notification = notificationBuilder.build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        foregroundStarted = true
        true
    } catch (error: Exception) {
        // Generation keeps running on the app scope when an OEM rejects the FGS request. The
        // failure is logged because the device's battery policy can then still interrupt it.
        Log.w(TAG, "Unable to start chat-generation foreground service", error)
        false
    }

    private fun buildLaunchPendingIntent(): PendingIntent = PendingIntent.getActivity(
        this,
        0,
        packageManager.getLaunchIntentForPackage(packageName),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /** Notification action: jump straight to Settings → Agent activity. */
    private fun buildRunsPendingIntent(): PendingIntent = PendingIntent.getActivity(
        this,
        1,
        Intent(this, RouteActivity::class.java).setAction(ACTION_OPEN_RUNS),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /** One pending renewal, WAKE_LOCK_REARM_MS from now (a repeated start replaces it). */
    private fun scheduleRearm() {
        mainHandler.removeCallbacks(rearm)
        mainHandler.postDelayed(rearm, WAKE_LOCK_REARM_MS)
    }

    private fun acquireWakeLock(force: Boolean = false) {
        val lock = wakeLock ?: getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "rikkahub:chat_generation")
            ?.also {
                it.setReferenceCounted(false)
                wakeLock = it
            }
            ?: return
        // Bounded hold: a partial wake lock must never outlive the work and drain the battery
        // off-screen. Each hold lapses after WAKE_LOCK_TIMEOUT_MS on its own; [force] re-acquires a
        // held lock (a start, and the renewal [rearm] makes while work is still requested; a
        // non-reference-counted lock acquired again restarts its timeout), and a stop or onDestroy
        // ends the renewals.
        if (force || !lock.isHeld) lock.acquire(WAKE_LOCK_TIMEOUT_MS)
    }

    /**
     * Pause in-flight generations when the device is critically hot
     * instead of letting the SoC throttle/abort native inference. Registered only while a
     * generation foreground service is alive, so idle app time costs nothing.
     */
    private fun registerThermalListener() {
        if (thermalListener != null) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val powerManager = getSystemService(PowerManager::class.java) ?: return
        val listener = PowerManager.OnThermalStatusChangedListener { status ->
            ThermalPauseGuard.onThermalStatus(status)
        }
        runCatching { powerManager.addThermalStatusListener(listener) }
            .onSuccess { thermalListener = listener }
            .onFailure { Log.w(TAG, "Unable to register thermal listener", it) }
    }

    private fun unregisterThermalListener() {
        val listener = thermalListener ?: return
        thermalListener = null
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        runCatching {
            getSystemService(PowerManager::class.java)?.removeThermalStatusListener(listener)
        }.onFailure { Log.w(TAG, "Unable to unregister thermal listener", it) }
    }

    private fun releaseWakeLock() {
        runCatching {
            wakeLock?.takeIf { it.isHeld }?.release()
        }.onFailure { Log.w(TAG, "Unable to release chat-generation wake lock", it) }
        wakeLock = null
    }

    companion object : ChatForegroundGate {
        private const val ACTION_RECONCILE = "me.rerere.rikkahub.action.RECONCILE_CHAT_GENERATION_FGS"
        private const val NOTIFICATION_ID = 2002
        private const val STARTUP_TIMEOUT_MS = 5_000L

        /** P1.2.7 - upper bound on one partial-wake-lock hold (10 minutes). */
        private const val WAKE_LOCK_TIMEOUT_MS = 10L * 60_000L

        /** The hold is renewed this often while work runs, inside [WAKE_LOCK_TIMEOUT_MS]. */
        private const val WAKE_LOCK_REARM_MS = 9L * 60_000L
        private val shouldRun = AtomicBoolean(false)
        private val readiness = ForegroundServiceReadiness()

        override fun start(context: Context) {
            shouldRun.set(true)
            readiness.requestStart()
            runCatching {
                ContextCompat.startForegroundService(
                    context.applicationContext,
                    Intent(context, ChatGenerationForegroundService::class.java).apply {
                        action = ACTION_RECONCILE
                    },
                )
            }.onFailure {
                readiness.markUnavailable()
                Log.w(TAG, "Unable to request chat-generation foreground service", it)
            }
        }

        override suspend fun awaitReady(): Boolean = readiness.awaitReady(STARTUP_TIMEOUT_MS)

        override fun stop(context: Context) {
            shouldRun.set(false)
            readiness.requestStop()
            val serviceIntent = Intent(context, ChatGenerationForegroundService::class.java).apply {
                action = ACTION_RECONCILE
            }
            runCatching {
                // This delivers an ordered state reconciliation to an already-running FGS.
                // It avoids stopService() racing a new start and killing its service instance.
                context.applicationContext.startService(serviceIntent)
            }.recoverCatching {
                // If the platform refuses a normal background start, there is no active work
                // left according to the tracker, so a direct stop is safe as a last resort.
                context.applicationContext.stopService(serviceIntent)
            }.onFailure { Log.w(TAG, "Unable to stop chat-generation foreground service", it) }
        }
    }
}

/**
 * Starts and stops the foreground service that keeps a generation alive in the background.
 * [ChatService] reaches it through this seam so the chat-engine test rig can run turns without a
 * real service (Robolectric never confirms startForeground, so every model round waited out the
 * five-second startup timeout).
 */
interface ChatForegroundGate {
    fun start(context: Context)
    fun stop(context: Context)
    suspend fun awaitReady(): Boolean
}
