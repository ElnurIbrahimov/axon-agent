package me.rerere.rikkahub.service

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.content.edit
import androidx.core.net.toUri

private const val TAG = "ExactAlarmScheduler"
private const val EXTRA_JOB_ID = "exact_alarm_job_id"
private const val REQUEST_CODE_BASE = 420_000
private const val WORKFLOW_REQUEST_CODE_BASE = 440_000
private const val EXTRA_WORKFLOW_ID = "exact_alarm_workflow_id"
private const val EXTRA_SLOT_MS = "exact_alarm_slot_ms"
private const val WORKFLOW_SLOTS = "workflow_exact_slots"
private const val COMMITMENT_REQUEST_CODE_BASE = 560_000
private const val EXTRA_COMMITMENT_ID = "exact_alarm_commitment_id"

/**
 * Exact scheduling for user-scheduled "at time X" jobs.
 *
 * WorkManager's one-time requests are inexact by design (Doze can delay them by minutes to
 * hours), which is wrong for a user who asked for "remind me at 07:30" or a brief at 08:00.
 * Each fire now also gets an [AlarmManager.setExactAndAllowWhileIdle] alarm, except jobs that
 * repeat more often than hourly (exact wake-ups every few minutes are battery-hostile).
 *
 * The WorkManager request is deliberately KEPT as the fallback: if `SCHEDULE_EXACT_ALARM`
 * is not granted, OEMs restrict exact alarms, or the process is killed before the alarm is
 * armed, the inexact request still fires (and the worker's replay guard suppresses a
 * duplicate slot). Absolute epoch-millis alarms are immune to DST/timezone changes; cron
 * time-of-day jobs stay DST-safe through the zoned `nextExecution` math in
 * [CronJobScheduler.nextRunMs].
 */
internal object ExactAlarmScheduler {

    /**
     * Pure: a future fire gets an exact alarm when it is a one-shot ([cadenceMs] null) or its
     * job repeats no more often than hourly. Faster repeats stay on WorkManager.
     */
    fun shouldUseExactAlarm(fireAtMs: Long, nowMs: Long, cadenceMs: Long?): Boolean =
        fireAtMs > nowMs && (cadenceMs == null || cadenceMs >= MIN_EXACT_CADENCE_MS)

    private const val MIN_EXACT_CADENCE_MS = 60 * 60_000L

    fun canScheduleExactAlarms(context: Context): Boolean = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return false
            am.canScheduleExactAlarms()
        } else {
            true
        }
    }.getOrDefault(false)

    /** Best-effort; returns false (and logs) when the platform refuses exact alarms. */
    fun schedule(context: Context, jobId: String, fireAtMs: Long): Boolean {
        if (fireAtMs <= System.currentTimeMillis()) return false
        if (!canScheduleExactAlarms(context)) {
            Log.w(TAG, "exact alarm not granted; job $jobId falls back to the inexact WorkManager request")
            return false
        }
        return runCatching {
            val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return false
            // An alarm armed by an older build has no job data and would fire as well.
            am.cancel(pendingIntent(context, jobId, legacy = true))
            am.setExactAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                fireAtMs,
                pendingIntent(context, jobId),
            )
            Log.i(TAG, "exact alarm armed for job $jobId at $fireAtMs")
            true
        }.onFailure { Log.w(TAG, "exact alarm arming failed for job $jobId", it) }.getOrDefault(false)
    }

    fun cancel(context: Context, jobId: String) {
        runCatching {
            val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
            listOf(false, true).forEach { legacy -> am?.cancel(pendingIntent(context, jobId, legacy)) }
        }.onFailure { Log.w(TAG, "exact alarm cancel failed for $jobId", it) }
    }

    /**
     * Each job's alarm is told apart by the job id in the intent data: the request code comes
     * from the id's hash, which collides ("Aa" and "BB"), and extras never tell two pending
     * intents apart, so arming one job replaced another's alarm. [legacy] builds the data-less
     * intent older builds armed, only to cancel it.
     */
    private fun pendingIntent(context: Context, jobId: String, legacy: Boolean = false): PendingIntent = PendingIntent.getBroadcast(
        context,
        REQUEST_CODE_BASE + (jobId.hashCode() and 0xFFFF),
        Intent(context, CronExactAlarmReceiver::class.java).apply {
            action = CronExactAlarmReceiver.ACTION_EXACT_ALARM
            if (!legacy) data = ("axon-cron://job/" + android.net.Uri.encode(jobId)).toUri()
            putExtra(EXTRA_JOB_ID, jobId)
        },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    internal fun jobIdFrom(intent: Intent): String? =
        intent.getStringExtra(EXTRA_JOB_ID)?.takeIf { it.isNotBlank() }

    // -- Workflows at a wall-clock time: one exact alarm per workflow, for its next slot. -----

    private fun workflowSlots(context: Context) =
        context.applicationContext.getSharedPreferences(WORKFLOW_SLOTS, Context.MODE_PRIVATE)

    /**
     * Arms [workflowId]'s alarm for [slotMs] (replacing the previous slot's) and remembers the
     * slot, so an alarm for a slot that has already fired is recognised as stale.
     */
    fun scheduleWorkflow(context: Context, workflowId: String, slotMs: Long): Boolean {
        if (slotMs <= System.currentTimeMillis() || !canScheduleExactAlarms(context)) return false
        workflowSlots(context).edit { putLong(workflowId, slotMs) }
        return runCatching {
            val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return false
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, slotMs, workflowAlarmIntent(context, workflowId, slotMs)); true
        }.onFailure { Log.w(TAG, "exact alarm arming failed for workflow $workflowId", it) }.getOrDefault(false)
    }

    fun cancelWorkflow(context: Context, workflowId: String) {
        consumeWorkflowSlot(context, workflowId)
        runCatching {
            (context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager)?.cancel(workflowAlarmIntent(context, workflowId, 0L))
        }.onFailure { Log.w(TAG, "exact alarm cancel failed for workflow $workflowId", it) }
    }

    /** The slot's fire has started: an alarm for it that arrives late must not fire it again. */
    fun consumeWorkflowSlot(context: Context, workflowId: String) {
        workflowSlots(context).edit { remove(workflowId) }
    }

    /** The workflow [intent] is the alarm for, when it is for the slot that workflow is armed for now. */
    internal fun armedWorkflowFor(context: Context, intent: Intent): String? {
        val workflowId = intent.getStringExtra(EXTRA_WORKFLOW_ID)?.takeIf { it.isNotBlank() } ?: return null
        val slot = intent.getLongExtra(EXTRA_SLOT_MS, -1L)
        return workflowId.takeIf { slot > 0 && workflowSlots(context).getLong(workflowId, -2L) == slot }
    }

    internal fun workflowAlarmIntent(context: Context, workflowId: String, slotMs: Long): PendingIntent = PendingIntent.getBroadcast(
        context,
        WORKFLOW_REQUEST_CODE_BASE + (workflowId.hashCode() and 0xFFFF),
        workflowAlarm(context, workflowId, slotMs),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    /** The broadcast a workflow's alarm delivers; the workflow id in the data keeps each workflow's alarm its own. */
    internal fun workflowAlarm(context: Context, workflowId: String, slotMs: Long): Intent =
        Intent(context, CronExactAlarmReceiver::class.java).apply {
            action = CronExactAlarmReceiver.ACTION_WORKFLOW_ALARM
            data = ("axon-wf://workflow/" + android.net.Uri.encode(workflowId)).toUri()
            putExtra(EXTRA_WORKFLOW_ID, workflowId)
            putExtra(EXTRA_SLOT_MS, slotMs)
        }

    // -- A commitment's due time: one exact alarm per dated to-do (T2). ------------------------

    /** Arms (or moves) commitment [commitmentId]'s alarm to [dueAt]; false when past or not allowed. */
    fun scheduleCommitment(context: Context, commitmentId: String, dueAt: Long): Boolean {
        if (dueAt <= System.currentTimeMillis()) return false
        if (!canScheduleExactAlarms(context)) {
            Log.w(TAG, "exact alarm not granted; commitment $commitmentId rings with the hourly nudge pass")
            return false
        }
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return false
        return try {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, dueAt, commitmentAlarmIntent(context, commitmentId))
            true
        } catch (e: SecurityException) {
            Log.w(TAG, "exact alarm arming refused for commitment $commitmentId", e)
            false
        }
    }

    fun cancelCommitment(context: Context, commitmentId: String) {
        (context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager)?.cancel(commitmentAlarmIntent(context, commitmentId))
    }

    /** Its own request-code base, and the id in the data so each commitment keeps its own alarm. */
    private fun commitmentAlarmIntent(context: Context, commitmentId: String): PendingIntent = PendingIntent.getBroadcast(
        context,
        COMMITMENT_REQUEST_CODE_BASE + (commitmentId.hashCode() and 0xFFFF),
        Intent(context, CronExactAlarmReceiver::class.java).apply {
            action = CronExactAlarmReceiver.ACTION_COMMITMENT_DUE
            data = ("axon-due://commitment/" + android.net.Uri.encode(commitmentId)).toUri()
            putExtra(EXTRA_COMMITMENT_ID, commitmentId)
        },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    internal fun commitmentIdFrom(intent: Intent): String? =
        intent.getStringExtra(EXTRA_COMMITMENT_ID)?.takeIf { it.isNotBlank() }
}
