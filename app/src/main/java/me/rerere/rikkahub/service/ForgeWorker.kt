package me.rerere.rikkahub.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.app.PendingIntent
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import me.rerere.rikkahub.bootRestoreGate
import me.rerere.rikkahub.R
import me.rerere.rikkahub.RouteActivity
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.forge.ForgeEngine
import me.rerere.rikkahub.utils.NotificationProgressSpec
import me.rerere.rikkahub.utils.NotificationUtil
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

private const val TAG = "ForgeWorker"

/**
 * Forge round - the daily skill-foundry pass.
 *
 * Periodic runs only happen when `Settings.forgeEnabled` is on; the manual "Run Forge now"
 * path enqueues a one-shot with [KEY_MANUAL] and runs regardless of the toggle (explicit
 * user intent). Either way the engine does the heavy lifting; this worker schedules,
 * records the last-run stamp, and surfaces the proposal notification.
 */
/** Deep-link extra: open the Skills page (Forge section). */
internal const val EXTRA_OPEN_SKILLS = "openSkills"

class ForgeWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params), KoinComponent {

    private val engine: ForgeEngine by inject()
    private val settingsStore: SettingsStore by inject()

    override suspend fun doWork(): Result {
        // A WorkManager-only wakeup must not race a staged restore install.
        bootRestoreGate.await()
        val manual = inputData.getBoolean(KEY_MANUAL, false)
        val settings = settingsStore.settingsFlowRaw.first()
        if (!manual && automationsPaused(settings)) return Result.success()
        if (!manual && !settings.forgeEnabled) return Result.success()
        // A pass makes many model calls; as an ordinary background job the system stops it after
        // about ten minutes, part-way. Run in the foreground like scheduled jobs and workflows.
        BackgroundRunForeground.promote(
            context = applicationContext,
            worker = this,
            runLabel = applicationContext.getString(me.rerere.rikkahub.R.string.forge_background_run_label),
        )

        return try {
            val outcome = engine.runOnce(applicationContext.filesDir)
            if (outcome !is ForgeEngine.Outcome.Failed) {
                settingsStore.update { it.copy(forgeLastRunAtMs = System.currentTimeMillis()) }
            }
            when (outcome) {
                is ForgeEngine.Outcome.Proposed -> {
                    Log.i(TAG, "forge proposed ${outcome.skillName} (testPassed=${outcome.testPassed})")
                    postProposalNotification(outcome.skillName, outcome.testPassed)
                }
                is ForgeEngine.Outcome.NothingToForge ->
                    Log.i(TAG, "forge: nothing to forge (${outcome.reason})")
                is ForgeEngine.Outcome.Rejected ->
                    Log.i(TAG, "forge: draft rejected (${outcome.reason})")
                is ForgeEngine.Outcome.Failed ->
                    Log.w(TAG, "forge: pass failed (${outcome.reason})")
            }
            Result.success()
        } catch (t: CancellationException) {
            throw t
        } catch (t: Throwable) {
            Log.w(TAG, "forge pass crashed", t)
            Result.success()
        }
    }

    private fun postProposalNotification(skillName: String, testPassed: Boolean) {
        val ctx = applicationContext
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Forge proposals", NotificationManager.IMPORTANCE_DEFAULT)
            )
        }
        val intent = Intent(ctx, RouteActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            // The notification used to open the app generically; deep-link to
            // the Skills page where the Forge section lives.
            putExtra(EXTRA_OPEN_SKILLS, true)
        }
        val pending = PendingIntent.getActivity(
            ctx,
            skillName.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        NotificationUtil.notify(ctx, CHANNEL_ID, NOTIFICATION_ID_BASE + skillName.hashCode()) {
            title = "Forge drafted a skill"
            content = "$skillName - ${if (testPassed) "test passed" else "test failed (review before enabling)"}"
            category = NotificationCompat.CATEGORY_STATUS
            autoCancel = true
            contentIntent = pending
            progress = NotificationProgressSpec(percent = 100)
        }
    }

    companion object {
        internal const val WORK_NAME = "forge_daily"
        internal const val WORK_NAME_MANUAL = "forge_manual"
        internal const val KEY_MANUAL = "manual"
        private const val CHANNEL_ID = "forge_proposals"
        private const val NOTIFICATION_ID_BASE = 741_000

        /** Idempotent (KEEP) daily registration; safe to call on every app start. */
        fun schedule(context: Context) {
            val req = PeriodicWorkRequestBuilder<ForgeWorker>(24, TimeUnit.HOURS)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiresBatteryNotLow(true)
                        .build()
                )
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                req,
            )
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
        }

        /** "Run Forge now": one manual pass; KEEP so double-taps do not stack passes. */
        fun enqueueNow(context: Context) {
            val req = OneTimeWorkRequestBuilder<ForgeWorker>()
                .setInputData(workDataOf(KEY_MANUAL to true))
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                WORK_NAME_MANUAL,
                ExistingWorkPolicy.KEEP,
                req,
            )
        }
    }
}
