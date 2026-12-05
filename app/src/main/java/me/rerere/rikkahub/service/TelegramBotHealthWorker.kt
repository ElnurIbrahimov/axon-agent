package me.rerere.rikkahub.service

import android.app.ActivityManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit
import me.rerere.rikkahub.bootRestoreGate
import me.rerere.rikkahub.data.telegram.TelegramBotPreferences
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

private const val TAG = "TelegramBotHealth"
private const val HEALTH_WORK_NAME = "telegram_bot_health"
// Hourly: the poll loop's own stall checker restarts a dead loop; this is only the backstop.
private const val HEALTH_INTERVAL_MIN = 60L

/**
 * Periodic health probe for [TelegramBotService]. If the bot is configured + enabled
 * but the service isn't currently running (OEM aggressive task-killing on Xiaomi /
 * Samsung / Honor / etc., or a crash that wasn't auto-revived), re-start it.
 *
 * Runs every [HEALTH_INTERVAL_MIN] minutes via WorkManager. Self-cancels if the user
 * disables the bot from Settings (the worker reads `current()` fresh each invocation).
 *
 * The earlier `dataSync` foreground-service-type bug ([commit on this branch] — see
 * AndroidManifest swap to specialUse) was the dominant cause of bot kills — this
 * worker is defense-in-depth for everything ELSE that can kill a foreground service:
 * background-process-limit on aggressive ROMs, OOM kills, surprise app standby, etc.
 */
class TelegramBotHealthWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params), KoinComponent {

    private val telegramPrefs: TelegramBotPreferences by inject()

    override suspend fun doWork(): Result {
        // Reads the restored telegram store; wait for the install to settle.
        bootRestoreGate.await()
        val cfg = runCatching { telegramPrefs.current() }.onFailure { me.rerere.rikkahub.data.ai.tools.logReadbackFailure(it) }.getOrNull()
        if (cfg == null || !cfg.isUsable) {
            Log.i(TAG, "doWork: bot disabled or unconfigured, no-op")
            return Result.success()
        }
        if (isServiceRunning()) {
            return Result.success()
        }
        Log.w(TAG, "doWork: bot is enabled but service isn't running — restarting")
        runCatching {
            TelegramBotService.start(applicationContext)
        }.onFailure { error ->
            if (!isFgsStartBlocked(error)) {
                Log.e(TAG, "doWork: failed to restart service", error)
                return@onFailure
            }
            // Android 12+ refuses foreground-service starts from the
            // background; every probe used to log-and-no-op while the bot stayed dead and
            // the user got no signal. Reviving needs a user action, so post ONE actionable
            // notification (fixed id: later probes replace, never stack).
            Log.w(TAG, "doWork: FGS start blocked from background; asking the user to whitelist")
            notifyReviveBlocked()
        }
        return Result.success()
    }

    /**
     * Whether [TelegramBotService] is currently a live process-component for this app.
     * `getRunningServices` is restricted to the calling app's services on Android 8+,
     * which is exactly what we want — we're checking ourselves.
     */
    @Suppress("DEPRECATION")
    private fun isServiceRunning(): Boolean {
        val am = applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            ?: return false
        return am.getRunningServices(Int.MAX_VALUE).any {
            it.service.className == TelegramBotService::class.java.name
        }
    }

    /**
     * ONE notification (fixed id, replaced by later probes) that tells the
     * user how to revive a bot that Android's background-FGS rules keep from starting:
     * whitelist the app from battery optimization and open it once.
     */
    private fun notifyReviveBlocked() {
        runCatching {
            val context = applicationContext
            val manager = NotificationManagerCompat.from(context)
            if (manager.getNotificationChannel(REVIVE_CHANNEL_ID) == null) {
                manager.createNotificationChannel(
                    NotificationChannel(
                        REVIVE_CHANNEL_ID,
                        "Bot health",
                        NotificationManager.IMPORTANCE_DEFAULT,
                    )
                )
            }
            val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val pending = PendingIntent.getActivity(
                context,
                0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val text = "Android is blocking the bot's background restart. Whitelist " +
                "Axon Agent from battery optimization, then open the app once to revive it."
            try {
                manager.notify(
                    REVIVE_NOTIF_ID,
                    NotificationCompat.Builder(context, REVIVE_CHANNEL_ID)
                        .setSmallIcon(me.rerere.rikkahub.R.drawable.ic_notif_telegram)
                        .setContentTitle("Telegram bot can't restart")
                        .setContentText(text)
                        .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                        .setAutoCancel(true)
                        .setContentIntent(pending)
                        .build(),
                )
            } catch (_: SecurityException) {
                // POST_NOTIFICATIONS not granted - the doctor row still surfaces this state.
            }
        }.onFailure { Log.w(TAG, "notifyReviveBlocked failed", it) }
    }

    companion object {
        /**
         * Schedule (or no-op-replace) the periodic health probe. Idempotent — calls from
         * `AxonApp.onCreate` and `CronBootReceiver` both end up with a single registered
         * worker thanks to `ExistingPeriodicWorkPolicy.KEEP`.
         */
        fun schedule(context: Context) {
            val req = PeriodicWorkRequestBuilder<TelegramBotHealthWorker>(
                HEALTH_INTERVAL_MIN, TimeUnit.MINUTES
            ).build()
            // UPDATE (keeps the enqueue time): an install armed every 30 minutes moves to hourly.
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                HEALTH_WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                req
            )
        }

        /** Cancel the probe, e.g. when the user disables the bot from Settings. */
        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(HEALTH_WORK_NAME)
        }

        private const val REVIVE_CHANNEL_ID = "telegram_bot_health"
        private const val REVIVE_NOTIF_ID = 731_001
    }
}

/**
 * True when the failure is Android 12+'s background FGS-start block.
 * Matched by class NAME: the class does not exist below API 31, so a direct type check
 * would crash on older devices.
 */
internal fun isFgsStartBlocked(error: Throwable): Boolean =
    error::class.java.name == "android.app.ForegroundServiceStartNotAllowedException" ||
        generateSequence(error.cause) { it.cause }
            .any { it::class.java.name == "android.app.ForegroundServiceStartNotAllowedException" }
