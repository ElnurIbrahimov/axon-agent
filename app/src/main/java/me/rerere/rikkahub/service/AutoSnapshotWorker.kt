package me.rerere.rikkahub.service

import android.content.Context
import me.rerere.rikkahub.R
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.withLock
import me.rerere.rikkahub.bootRestoreGate
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.sync.AutoSnapshotRunner
import me.rerere.rikkahub.data.sync.RestoreTest
import me.rerere.rikkahub.data.sync.SafeBackupRunner
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import org.koin.core.component.inject

private const val TAG = "AutoSnapshotWorker"

/**
 * L10 10-BG-05 - the auto-snapshot runner previously ran only inside the launch-sweep
 * cluster, so a due snapshot was never taken while the app stayed closed. This worker is
 * scheduled for the due time (AutoSnapshotRunner.scheduleNext) and re-arms itself after a
 * successful run, so snapshots keep happening in the background. Since S11 it is the only
 * place a snapshot is taken: the due one waits for the charger, and a second request takes it
 * without the charger once it is two days late (AutoSnapshotPolicy.UNCHARGED_AFTER_MS);
 * whichever runs first takes it. Failures intentionally do not re-arm: the timestamp only
 * advances on success, so the other request, or the re-arm at the next app start (the launch
 * sweep only arms, it never builds the zip), tries again.
 */
class AutoSnapshotWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params), KoinComponent {

    private val settingsStore: SettingsStore by inject()

    override suspend fun doWork(): Result {
        // A WorkManager-only wakeup must not race a staged restore install.
        bootRestoreGate.await()
        // The runner returns the stamp to arm from: a fresh success stamp, the stored stamp
        // when not due yet, or null on failure. null -> no re-arm (the other request, charging
        // or uncharged, is still pending and retries; the launch only re-arms both, matching the
        // runner's success-only timestamp advance).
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
                runRestoreTestIfDue(applicationContext) { get<SafeBackupRunner>().restoreTest() }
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

/**
 * The weekly restore test, run by whichever worker gets there first once it is due (this one
 * after an auto snapshot, [SafeBackupWorker] after the nightly backup): the newest auto snapshot
 * and, through [safeBackup], the newest nightly safe backup are each restored into a scratch
 * copy. Auto snapshots are off by default, so the safe backup is often the only copy tested.
 * The week's result is kept for Today and the Backup page; a failure is posted.
 */
internal suspend fun runRestoreTestIfDue(context: Context, safeBackup: suspend () -> RestoreTest.Outcome?) {
    RestoreTest.running.withLock {
        if (!RestoreTest.isDue(context)) return
        val newest = AutoSnapshotRunner.listSnapshots(AutoSnapshotRunner.snapshotDirectory(context.noBackupFilesDir))
            .firstOrNull { it.name.startsWith(me.rerere.rikkahub.data.sync.AutoSnapshotPolicy.FILE_PREFIX) }
        val outcomes = listOfNotNull(newest?.let { RestoreTest.run(context, it) }, safeBackup())
        val outcome = RestoreTest.verdict(outcomes) ?: return
        RestoreTest.save(context, outcome)
        if (!outcome.ok) postRestoreTestFailed(context, outcome)
    }
}

/** A copy that failed its restore test: posted with the other backup alerts, opens Backup. */
internal fun postRestoreTestFailed(ctx: Context, outcome: RestoreTest.Outcome) {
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

/** The safe-backup channel: a failed restore test belongs with the other backup alerts. */
private const val RESTORE_TEST_CHANNEL = "safe_backup"
private const val RESTORE_TEST_NOTIFICATION_ID = 7341
