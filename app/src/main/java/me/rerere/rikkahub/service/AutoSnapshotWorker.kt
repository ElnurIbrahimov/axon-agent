package me.rerere.rikkahub.service

import android.content.Context
import me.rerere.rikkahub.R
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import kotlinx.coroutines.flow.first
import me.rerere.rikkahub.bootRestoreGate
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.sync.AutoSnapshotRunner
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import org.koin.core.component.inject

private const val TAG = "AutoSnapshotWorker"

/**
 * L10 10-BG-05 - the auto-snapshot runner previously ran only inside the launch-sweep
 * cluster, so a due snapshot was never taken while the app stayed closed. This worker is
 * scheduled for the due time (AutoSnapshotRunner.scheduleNext) and re-arms itself after a
 * successful run, so snapshots keep happening in the background. Failures intentionally do
 * not re-arm: the timestamp only advances on success, so the launch sweep retries on the
 * next app start (same semantics the runner always had).
 */
class AutoSnapshotWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params), KoinComponent {

    private val settingsStore: SettingsStore by inject()

    /** Once a week, the newest snapshot is unpacked and checked; a failure is posted. */
    private suspend fun runRestoreTestIfDue() {
        val ctx = applicationContext
        if (!me.rerere.rikkahub.data.sync.RestoreTest.isDue(ctx)) return
        val newest = AutoSnapshotRunner.listSnapshots(AutoSnapshotRunner.snapshotDirectory(ctx.noBackupFilesDir))
            .firstOrNull { it.name.startsWith(me.rerere.rikkahub.data.sync.AutoSnapshotPolicy.FILE_PREFIX) } ?: return
        val outcome = me.rerere.rikkahub.data.sync.RestoreTest.run(ctx, newest)
        me.rerere.rikkahub.data.sync.RestoreTest.save(ctx, outcome)
        if (!outcome.ok) postRestoreTestFailed(outcome)
    }

    private fun postRestoreTestFailed(outcome: me.rerere.rikkahub.data.sync.RestoreTest.Outcome) {
        val ctx = applicationContext
        val nm = ctx.getSystemService(android.app.NotificationManager::class.java)
        if (nm.getNotificationChannel(RESTORE_TEST_CHANNEL) == null) {
            nm.createNotificationChannel(
                android.app.NotificationChannel(
                    RESTORE_TEST_CHANNEL,
                    ctx.getString(R.string.safe_backup_channel),
                    android.app.NotificationManager.IMPORTANCE_DEFAULT,
                ),
            )
        }
        val open = android.app.PendingIntent.getActivity(
            ctx,
            RESTORE_TEST_NOTIFICATION_ID,
            android.content.Intent(ctx, me.rerere.rikkahub.RouteActivity::class.java).apply {
                action = me.rerere.rikkahub.ACTION_OPEN_BACKUP
                flags = android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE,
        )
        me.rerere.rikkahub.utils.NotificationUtil.notify(ctx, RESTORE_TEST_CHANNEL, RESTORE_TEST_NOTIFICATION_ID) {
            title = ctx.getString(R.string.restore_test_failed_title)
            content = ctx.getString(R.string.restore_test_failed_text, outcome.snapshot, outcome.detail.orEmpty())
            category = androidx.core.app.NotificationCompat.CATEGORY_STATUS
            autoCancel = true
            useBigTextStyle = true
            contentIntent = open
        }
    }

    override suspend fun doWork(): Result {
        // A WorkManager-only wakeup must not race a staged restore install.
        bootRestoreGate.await()
        // The runner returns the stamp to arm from: a fresh success stamp, the stored stamp
        // when not due yet, or null on failure. null -> no re-arm (the launch sweep retries
        // on the next app start, matching the runner's success-only timestamp advance).
        val stamp = runCatching {
            AutoSnapshotRunner.runIfDue(
                context = applicationContext,
                backupManager = get(),
                settingsStore = settingsStore,
            )
        }.onFailure {
            Log.w(TAG, "auto snapshot worker run failed", it)
        }.getOrNull()
        if (stamp != null) {
            // The restore test first: the re-arm below replaces the work running under this
            // name, which cancelled this worker before the test ever ran.
            try {
                runRestoreTestIfDue()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "restore test did not run", e)
            }
            val settings = settingsStore.settingsFlowRaw.first()
            AutoSnapshotRunner.scheduleNext(
                context = applicationContext,
                enabled = settings.autoSnapshotEnabled,
                lastRunAtEpochMs = stamp,
                intervalDays = settings.autoSnapshotIntervalDays,
            )
        }
        return Result.success()
    }
}

/** The safe-backup channel: a failed restore test belongs with the other backup alerts. */
private const val RESTORE_TEST_CHANNEL = "safe_backup"
private const val RESTORE_TEST_NOTIFICATION_ID = 7341
