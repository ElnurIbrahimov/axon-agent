package me.rerere.rikkahub.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.first
import me.rerere.rikkahub.bootRestoreGate
import me.rerere.rikkahub.R
import me.rerere.rikkahub.RouteActivity
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.dao.CommitmentDao
import me.rerere.rikkahub.data.commitments.sameCommitment
import me.rerere.rikkahub.data.db.entity.CommitmentEntity
import me.rerere.rikkahub.utils.NotificationUtil
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

private const val TAG = "CommitmentNudge"

/** Deep-link extra: the nudge notification opens the commitments ledger. */
internal const val EXTRA_OPEN_COMMITMENTS = "openCommitments"

/** Nudge when a commitment is due within this window (a "heads up", not a late alarm). */
internal const val NUDGE_WINDOW_MS = 60 * 60 * 1000L

/** Per-row quiet window: never nudge the same row more than once a day. */
internal const val NUDGE_QUIET_MS = 24 * 60 * 60 * 1000L

private const val COMMITMENT_NUDGE_CHANNEL_ID = "commitment_nudges"
internal const val COMMITMENT_NUDGE_NOTIFICATION_ID = 7502

/** Rows more than this far overdue stop nagging (ledger keeps them). */
internal const val NUDGE_OVERDUE_FLOOR_MS = 7 * 24 * 60 * 60 * 1000L

/**
 * D-8 program Phase 8 - pure selection for the nudge pass: open rows due within the
 * window that weren't nudged inside the quiet window, earliest first. Extracted so the
 * boundary logic is unit-testable without WorkManager or Room.
 */
internal fun nudgeCandidates(
    rows: List<CommitmentEntity>,
    nowMs: Long,
    windowMs: Long = NUDGE_WINDOW_MS,
    quietMs: Long = NUDGE_QUIET_MS,
    overdueFloorMs: Long = NUDGE_OVERDUE_FLOOR_MS,
): List<CommitmentEntity> = rows
    .filter { row ->
        row.status == "open" &&
            row.dueAt != null &&
            row.dueAt <= nowMs + windowMs &&
            row.dueAt >= nowMs - overdueFloorMs &&
            (row.nudgedAt == null || row.nudgedAt < nowMs - quietMs)
    }
    .sortedBy { it.dueAt }

/**
 * Legacy duplicate rows still nudge on their own clocks; collapse the selected
 * candidates into same-promise groups (earliest first) so one notification covers a group
 * and the whole group's quiet clocks advance together.
 */
internal fun groupNudgeCandidates(candidates: List<CommitmentEntity>): List<List<CommitmentEntity>> {
    val groups = mutableListOf<MutableList<CommitmentEntity>>()
    for (row in candidates) {
        val group = groups.firstOrNull { sameCommitment(it.first().text, row.text) }
        if (group != null) group += row else groups += mutableListOf(row)
    }
    return groups
}

/**
 * D-8 program Phase 8 - proactive nudge for due commitments (deferred item from SOTA 2.4).
 * Runs on the hourly periodic slot from AxonApp, always: armed calendar cues ride the same pass
 * whether nudges are on or off; the nudge itself re-checks the toggle and the waking-hours window.
 * At most one notification per pass; each surfaced row is stamped so the quiet window
 * holds. Failures retry; the ledger itself is never at risk.
 */
class CommitmentNudgeWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params), KoinComponent {

    private val dao: CommitmentDao by inject()
    private val settingsStore: SettingsStore by inject()
    // Done/Snooze actions from the nudge notification.
    private val commitmentStore: me.rerere.rikkahub.data.commitments.CommitmentStore by inject()
    // Memory plan 2 - armed calendar cues ride this pass instead of a worker of their own.
    private val intentionFirer: me.rerere.rikkahub.data.intentions.IntentionFirer by inject()

    override suspend fun doWork(): Result {
        // A WorkManager-only wakeup must not race a staged restore install.
        bootRestoreGate.await()
        // The 3-day notification history (OTPs, private messages) is pruned every hour too, before
        // any gate: at app start and in the charging-and-idle maintenance alone, rows outlived 3 days.
        pruneNotificationHistory()
        val settings = runCatching { settingsStore.settingsFlowRaw.first() }.onFailure { me.rerere.rikkahub.data.ai.tools.logReadbackFailure(it) }.getOrNull()
            ?: return Result.retry()
        if (automationsPaused(settings)) return Result.success()
        val now = System.currentTimeMillis()
        // Calendar cues: "before the meeting with X". They are his armed cues, not nudges, so they
        // run whether nudges are on or off and at any hour. Never throws, so it cannot cost the nudge.
        intentionFirer.calendarPass(now)
        if (!settings.commitmentNudgesEnabled) return Result.success()
        // A reboot clears the dated to-dos' own alarms (T2): arm the next day's again, at any hour.
        // Arming replaces a commitment's alarm, so this is harmless when they are still set.
        rearmDueAlarms(now)
        // Day-part window: nudges outside waking hours read as nagging. Checked before the nudge
        // DB work, so an out-of-window wake does only the calendar pass above.
        val hourOfDay = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
        if (hourOfDay < NUDGE_WINDOW_START_HOUR || hourOfDay >= NUDGE_WINDOW_END_HOUR) {
            return Result.success()
        }

        return try {
            // Return elapsed snoozes to the open ledger first.
            dao.reopenDueSnoozes(now)
            val rows = dao.dueForNudge(windowEnd = now + NUDGE_WINDOW_MS, quietSince = now - NUDGE_QUIET_MS)
            val groups = groupNudgeCandidates(nudgeCandidates(rows, now))
            // Load-guarded read (BootRestoreGateCoverageTest forbids the
            // placeholder flow in workers): computed once per pass.
            val hideOnLock = settingsStore.settingsFlowRaw.first()
                .displaySetting.hideNotificationContentOnLockScreen
            if (groups.isNotEmpty() && postNudge(groups.map { it.first() }, hideOnLock)) {
                // Stamp only when the notification actually
                // posted: stamping a skipped post (no permission) silenced the row 24h.
                // Stamp the WHOLE group (suppressed siblings included) so a
                // duplicate cannot re-nag the next pass on its own clock.
                dao.markNudged(groups.flatten().map { it.id }, now)
            }
            Result.success()
        } catch (t: kotlinx.coroutines.CancellationException) {
            throw t
        } catch (t: Throwable) {
            Log.w(TAG, "commitment nudge pass failed", t)
            Result.retry()
        }
    }

    private fun postNudge(candidates: List<CommitmentEntity>, hideOnLockScreen: Boolean): Boolean =
        postCommitmentNudge(applicationContext, candidates, hideOnLockScreen)

    private suspend fun pruneNotificationHistory() {
        try {
            getKoin().getOrNull<me.rerere.rikkahub.data.notifications.NotificationHistoryStore>()?.prune()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "notification history prune failed; the nudge pass still runs", e)
        }
    }

    private suspend fun rearmDueAlarms(now: Long) {
        try {
            rearmCommitmentDueAlarms(applicationContext, dao, now)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "re-arming the due alarms failed; the nudge pass still runs", e)
        }
    }

    companion object {
        private const val WORK_NAME = "commitment_nudge"

        /** Nudges only inside waking hours (mirrors the companion day-parts). */
        internal const val NUDGE_WINDOW_START_HOUR = 8
        internal const val NUDGE_WINDOW_END_HOUR = 22

        fun schedule(context: Context) {
            // Was 30 min (48 wakes/day). Hourly + the day-part window = 24
            // wakes/day, ~14 of them doing work; the nudge still lands within an hour of
            // becoming due, which the NUDGE_WINDOW_MS selection already tolerates.
            val req = PeriodicWorkRequestBuilder<CommitmentNudgeWorker>(1, TimeUnit.HOURS)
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
    }
}

/**
 * The nudge notification for [candidates] (the first, and how many more), with Done and Snooze for
 * the first. Posted by the hourly pass (untagged: one grouped nudge) and by a dated to-do's own
 * alarm, tagged with that to-do's id ([tag]) so one ring never replaces another. False when it
 * could not be posted (no notification permission).
 */
internal fun postCommitmentNudge(
    ctx: Context,
    candidates: List<CommitmentEntity>,
    hideOnLockScreen: Boolean,
    tag: String? = null,
    /** No sound or vibration: a time the extractor guessed, rung outside waking hours. */
    silent: Boolean = false,
): Boolean {
    if (!NotificationUtil.hasNotificationPermission(ctx)) return false
    val nm = ctx.getSystemService(NotificationManager::class.java)
    if (nm.getNotificationChannel(COMMITMENT_NUDGE_CHANNEL_ID) == null) {
        nm.createNotificationChannel(
            NotificationChannel(COMMITMENT_NUDGE_CHANNEL_ID, "Commitment nudges", NotificationManager.IMPORTANCE_DEFAULT)
        )
    }
    val intent = Intent(ctx, RouteActivity::class.java).apply {
        flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        putExtra(EXTRA_OPEN_COMMITMENTS, true)
    }
    val pending = PendingIntent.getActivity(
        ctx,
        0,
        intent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
    val first = candidates.first()
    val content = if (candidates.size == 1) {
        first.text
    } else {
        ctx.getString(R.string.commitment_nudge_notif_more, first.text, candidates.size - 1)
    }
    // The nudge acts: Done closes the promise; Snooze defers it 3h.
    val donePi = PendingIntent.getBroadcast(
        ctx,
        first.id.hashCode() + 501_000,
        Intent(ctx, me.rerere.rikkahub.service.ChatNotificationActionReceiver::class.java).apply {
            action = me.rerere.rikkahub.service.ChatNotificationActionReceiver.ACTION_COMMITMENT_DONE
            putExtra(me.rerere.rikkahub.service.ChatNotificationActionReceiver.EXTRA_COMMITMENT_ID, first.id)
            tag?.let { putExtra(me.rerere.rikkahub.service.ChatNotificationActionReceiver.EXTRA_NUDGE_TAG, it) }
        },
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
    val snoozePi = PendingIntent.getBroadcast(
        ctx,
        first.id.hashCode() + 502_000,
        Intent(ctx, me.rerere.rikkahub.service.ChatNotificationActionReceiver::class.java).apply {
            action = me.rerere.rikkahub.service.ChatNotificationActionReceiver.ACTION_COMMITMENT_SNOOZE
            putExtra(me.rerere.rikkahub.service.ChatNotificationActionReceiver.EXTRA_COMMITMENT_ID, first.id)
            tag?.let { putExtra(me.rerere.rikkahub.service.ChatNotificationActionReceiver.EXTRA_NUDGE_TAG, it) }
        },
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
    NotificationUtil.notify(ctx, COMMITMENT_NUDGE_CHANNEL_ID, COMMITMENT_NUDGE_NOTIFICATION_ID, tag) {
        title = ctx.getString(R.string.commitment_nudge_notif_title)
        this.content = content
        category = NotificationCompat.CATEGORY_REMINDER
        contentIntent = pending
        autoCancel = true
        this.silent = silent
        // The promise text stays off the lock screen when asked.
        if (hideOnLockScreen) {
            publicTitle = ctx.getString(R.string.app_name)
            publicContent = ctx.getString(R.string.notification_locked_hidden)
        }
        actions = listOf(
            NotificationCompat.Action.Builder(
                0,
                ctx.getString(R.string.notif_action_done),
                donePi,
            ).build(),
            NotificationCompat.Action.Builder(
                0,
                ctx.getString(R.string.notif_action_snooze),
                snoozePi,
            ).build(),
        )
    }
    return true
}
