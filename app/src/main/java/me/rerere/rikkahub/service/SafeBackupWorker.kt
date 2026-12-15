package me.rerere.rikkahub.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.edit
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.flow.first
import me.rerere.rikkahub.ACTION_OPEN_BACKUP
import me.rerere.rikkahub.R
import me.rerere.rikkahub.RouteActivity
import me.rerere.rikkahub.bootRestoreGate
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.sync.SafeBackupRunner
import me.rerere.rikkahub.data.sync.safeBackupAttentionDue
import me.rerere.rikkahub.data.sync.safeBackupLaunchWarns
import me.rerere.rikkahub.data.sync.safeBackupNeedsAttention
import me.rerere.rikkahub.data.sync.safeBackupUnstartedSince
import me.rerere.rikkahub.utils.NotificationUtil
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import java.util.concurrent.TimeUnit

/**
 * The daily safe backup (see [SafeBackupRunner]), then its copy off the phone. Periodic runs only
 * happen while `Settings.safeBackupEnabled` is on; "Back up now" enqueues a one-shot with [KEY_MANUAL].
 * After a daily run (and at app launch), a failed run or three days without a success posts a
 * notification that opens the backup screen, at most once a day.
 */
class SafeBackupWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params), KoinComponent {

    private val runner: SafeBackupRunner by inject()
    private val settingsStore: SettingsStore by inject()

    override suspend fun doWork(): Result {
        // A WorkManager-only wakeup must not race a staged restore install.
        bootRestoreGate.await()
        val manual = inputData.getBoolean(KEY_MANUAL, false)
        val settingsNow = settingsStore.settingsFlowRaw.first()
        if (!manual && !settingsNow.safeBackupEnabled) return Result.success()
        // The system stops a long run and starts the worker again later. A daily run that already
        // wrote today's copy must not write and rotate again: that would push out older days.
        val force = inputData.getBoolean(KEY_FORCE, false)
        if (!manual && !force && safeBackupRanRecently(settingsNow.safeBackupLastSuccessAt, System.currentTimeMillis())) {
            return Result.success()
        }
        // A long run (VACUUM, zip, encrypt, verify, copy) can outlive the 10-minute worker cap;
        // a foreground run is not cut off there. Best-effort: the platform may refuse.
        val ctx = applicationContext
        runCatching {
            setForeground(BackgroundRunForeground.foregroundInfo(ctx, ctx.getString(R.string.safe_backup_running_notice), id))
        }.onFailure { Log.w("SafeBackupWorker", "safe backup could not run in the foreground; running in the background", it) }
        // "Back up now" sends its copy off the phone on any network; the nightly run waits for
        // Wi-Fi at send time, never as a worker constraint, so the phone copy is always written.
        runner.run(acceptShrink = manual, offPhoneAnyNetwork = manual) { previous, written -> postShrank(previous, written) }
        if (!manual) {
            val settings = settingsStore.settingsFlowRaw.first()
            val now = System.currentTimeMillis()
            if (safeBackupNeedsAttention(settings, now)) {
                notifyIfNeeded(ctx, settings, now)
            } else {
                NotificationUtil.cancel(applicationContext, NOTIFICATION_ID)
            }
            // Once a week the newest copy in his folder is opened the way a restore would open it.
            try {
                runRestoreTestIfDue(ctx) { runner.restoreTest() }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("SafeBackupWorker", "restore test did not run", e)
            }
        }
        // A failure is recorded and retried by the next daily run, not in a retry loop.
        return Result.success()
    }

    /** The backup came out far smaller than the last good one; older copies were kept. */
    private fun postShrank(
        previous: me.rerere.rikkahub.data.sync.SafeBackupBaseline,
        written: me.rerere.rikkahub.data.sync.SafeBackupResult,
    ) {
        val ctx = applicationContext
        ensureChannel(ctx)
        NotificationUtil.notify(ctx, CHANNEL_ID, SHRANK_NOTIFICATION_ID) {
            title = ctx.getString(R.string.safe_backup_shrank_title)
            content = ctx.getString(
                R.string.safe_backup_shrank_text,
                written.chats,
                android.text.format.Formatter.formatShortFileSize(ctx, written.bytes),
                previous.chats,
                android.text.format.Formatter.formatShortFileSize(ctx, previous.bytes),
            )
            category = NotificationCompat.CATEGORY_STATUS
            autoCancel = true
            useBigTextStyle = true
            contentIntent = openBackupIntent(ctx, SHRANK_NOTIFICATION_ID)
        }
    }

    companion object {
        internal const val WORK_NAME = "safe_backup"
        internal const val WORK_NAME_NOW = "safe_backup_now"
        internal const val KEY_MANUAL = "manual"

        /** A one-shot that runs even when today's copy exists (a new passphrase needs a copy under it). */
        internal const val KEY_FORCE = "force"
        private const val CHANNEL_ID = "safe_backup"
        private const val ATTENTION_PREFS = "safe_backup_attention"
        private const val KEY_ATTENTION_POSTED_AT = "posted_at"
        private const val KEY_UNSTARTED_SINCE = "unstarted_since"
        internal const val NOTIFICATION_ID = me.rerere.rikkahub.utils.NotificationIds.SAFE_BACKUP
        internal const val SHRANK_NOTIFICATION_ID = me.rerere.rikkahub.utils.NotificationIds.SAFE_BACKUP_SHRANK

        /**
         * Tells him the daily backup needs attention (the caller checked
         * [safeBackupNeedsAttention]); at most once a day, since every launch asks too.
         */
        fun notifyIfNeeded(context: Context, settings: Settings, now: Long = System.currentTimeMillis()) {
            val prefs = context.getSharedPreferences(ATTENTION_PREFS, Context.MODE_PRIVATE)
            if (!safeBackupAttentionDue(prefs.getLong(KEY_ATTENTION_POSTED_AT, 0L), now)) return
            prefs.edit { putLong(KEY_ATTENTION_POSTED_AT, now) }
            ensureChannel(context)
            val days = (now - settings.safeBackupLastSuccessAt) / TimeUnit.DAYS.toMillis(1)
            NotificationUtil.notify(context, CHANNEL_ID, NOTIFICATION_ID) {
                title = context.getString(R.string.safe_backup_notification_title)
                content = settings.safeBackupLastError.ifBlank {
                    if (settings.safeBackupLastSuccessAt == 0L) context.getString(R.string.safe_backup_never)
                    else context.resources.getQuantityString(R.plurals.safe_backup_notification_stale, days.toInt(), days)
                }
                category = NotificationCompat.CATEGORY_STATUS
                autoCancel = true
                useBigTextStyle = true
                contentIntent = openBackupIntent(context, NOTIFICATION_ID)
            }
        }

        /**
         * At launch: notices a backup that needs attention ([safeBackupLaunchWarns]), including
         * one switched on that has never run for [me.rerere.rikkahub.data.sync.SAFE_BACKUP_STALE_MS].
         */
        fun noticeAtLaunch(context: Context, settings: Settings, now: Long = System.currentTimeMillis()) {
            val prefs = context.getSharedPreferences(ATTENTION_PREFS, Context.MODE_PRIVATE)
            val stored = prefs.getLong(KEY_UNSTARTED_SINCE, 0L)
            val since = safeBackupUnstartedSince(settings, stored, now)
            if (since != stored) prefs.edit { putLong(KEY_UNSTARTED_SINCE, since) }
            if (safeBackupLaunchWarns(settings, since, now)) notifyIfNeeded(context, settings, now)
        }

        private fun ensureChannel(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, context.getString(R.string.safe_backup_channel), NotificationManager.IMPORTANCE_DEFAULT)
                )
            }
        }

        private fun openBackupIntent(context: Context, requestCode: Int): PendingIntent {
            val intent = Intent(context, RouteActivity::class.java).apply {
                action = ACTION_OPEN_BACKUP
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            return PendingIntent.getActivity(
                context,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        /** Idempotent (UPDATE) daily registration; safe to call on every app start. */
        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<SafeBackupWorker>(24, TimeUnit.HOURS)
                // It zips every chat and file: run it on the charger, not while the phone is
                // in use on battery. A run that never happens shows on the Backup page and its
                // settings row after three days.
                .setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).setRequiresCharging(true).build())
                .build()
            WorkManager.getInstance(context)
                .enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
            NotificationUtil.cancel(context, NOTIFICATION_ID)
        }

        /** "Back up now": one run; KEEP so a double tap does not queue a second one. */
        fun enqueueNow(context: Context) {
            val request = OneTimeWorkRequestBuilder<SafeBackupWorker>()
                .setInputData(workDataOf(KEY_MANUAL to true))
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME_NOW, ExistingWorkPolicy.KEEP, request)
        }
    }
}

/** A daily copy was written less than [SAFE_BACKUP_RERUN_GAP_MS] ago. */
internal fun safeBackupRanRecently(lastSuccessAt: Long, now: Long): Boolean =
    lastSuccessAt in (now - SAFE_BACKUP_RERUN_GAP_MS + 1)..now

internal const val SAFE_BACKUP_RERUN_GAP_MS = 20L * 60 * 60 * 1000
