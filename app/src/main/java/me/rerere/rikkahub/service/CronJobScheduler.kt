package me.rerere.rikkahub.service

import android.content.Context
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.Operation
import androidx.work.WorkInfo
import androidx.work.WorkManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity
import me.rerere.rikkahub.data.repository.ScheduledJobRepository
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import kotlin.math.max

/**
 * Held while a caller checks that a job's fire is not running and then replaces its pending
 * request: the exact alarm, and a re-arm that spares a running fire. Without it a fire WorkManager
 * started between the check and the replace was cancelled mid-run, and its cancel path re-armed
 * over the new request, so the slot was lost. Now such a fire waits for the gate at the top of
 * [CronJobWorker.doWork] and the replace stops it before it has written anything. Workers only
 * pass through the gate and never hold it, so nothing a holder waits for can wait on a worker.
 */
internal val cronFireGate = Mutex()

/**
 * An exact alarm delivered a moment before its own slot (clock jitter) is still that slot's alarm.
 * Exact alarms are only armed for jobs that fire hourly or less often, so the next slot is far
 * beyond this.
 */
private const val LATE_ALARM_GRACE_MS = 60_000L

/**
 * Schedules / unschedules cron job executions via WorkManager. Each scheduled job has
 * a unique work name "cron_job_<id>" so we can deterministically replace or cancel its
 * pending run.
 *
 * Recurring jobs re-schedule themselves at the end of CronJobWorker.doWork(). Boot
 * recovery happens via CronBootReceiver, and clock changes call rearmAllEnabled().
 */
class CronJobScheduler(
    private val context: Context,
    private val repo: ScheduledJobRepository,
    // Automation gates; defaults keep test constructions unchanged. Suspend,
    // so the app can read the loaded settings instead of the pre-load placeholder.
    private val pauseUntilProvider: suspend () -> Long = { 0L },
    private val quietHoursProvider: suspend () -> Pair<Int, Int>? = { null },
) {
    private val wm get() = WorkManager.getInstance(context)

    /**
     * Arm [job]'s next fire, replacing whatever is pending under its name.
     *
     * [replaceRunning] false leaves a fire that is RUNNING right now alone (boot, clock change,
     * resume): REPLACE cancelled it mid-generation, and the cancel path then consumed the slot.
     * The running fire's own tail re-arms from the live row when it ends. The check and the
     * replace happen under [cronFireGate], so a fire that starts in between is stopped before it
     * has done anything instead of mid-run. A natural fire's own re-arms keep the default,
     * because they run while their own work is still RUNNING.
     */
    suspend fun schedule(job: ScheduledJobEntity, replaceRunning: Boolean = true) {
        if (replaceRunning) {
            arm(job)
            return
        }
        cronFireGate.withLock {
            if (isRunning(job.id)) return
            arm(job)?.let { awaitApplied(it) }
        }
    }

    /** Writes [job]'s next run and enqueues it; null when the job can never fire again. */
    private suspend fun arm(job: ScheduledJobEntity): Operation? {
        val nowMs = System.currentTimeMillis()
        val nextRun = nextRunMs(job, nowMs)
        if (nextRun == null) {
            repo.update(terminalJobUpdate(job))
            cancelSchedule(job.id)
            return null
        }
        repo.update(job.copy(nextRunAtMs = nextRun))
        return enqueue(job, nextRun, nowMs)
    }

    /**
     * Re-arm after a run finished, from the row as it is NOW.
     *
     * The worker's own snapshot is minutes old by the time a run ends, so [schedule] (which
     * writes the whole row) is the wrong tool here: it reverted a disable / rename / prompt
     * edit the user made mid-run. This reads the live row, writes only nextRunAtMs, and
     * enqueues from the fresh schedule. A job that is off by now (it was its last run, it paused
     * itself, he switched it off) stays off and its schedule is cancelled, but never a run he asked
     * for himself: an approval that waits for this very run to end would be lost with it.
     */
    suspend fun rearmById(jobId: String) {
        val fresh = repo.getById(jobId) ?: return
        if (!fresh.enabled) {
            repo.setNextRunAtMs(jobId, null)
            cancelSchedule(jobId)
            return
        }
        val nowMs = System.currentTimeMillis()
        val nextRun = nextRunMs(fresh, nowMs)
        if (nextRun == null) {
            repo.setNextRunAtMs(jobId, null)
            cancelSchedule(jobId)
            return
        }
        repo.setNextRunAtMs(jobId, nextRun)
        enqueue(fresh, nextRun, nowMs)
    }

    /**
     * The on/off switch on the jobs screens. Only the `enabled` column is written, so a run that
     * ends at the same moment keeps the last-run time and count it writes. Off clears the next run
     * and cancels the pending fire, a manual run, a retry and the exact alarm, as before. On
     * re-arms from the row as stored; a fire that is running right now is left alone (its own end
     * re-arms from the row, which is on again), checked under [cronFireGate] as [schedule] does.
     *
     * A job that can never fire again (its window ended, its runs used up, a one-time job that
     * already ran) is not turned on: false, as when no job has [jobId].
     */
    suspend fun setEnabled(jobId: String, enabled: Boolean): Boolean {
        val job = repo.getById(jobId) ?: return false
        if (!enabled) {
            repo.setEnabled(jobId, false)
            repo.setNextRunAtMs(jobId, null)
            cancel(jobId)
            return true
        }
        if (nextRunMs(job.copy(enabled = true), System.currentTimeMillis()) == null) return false
        cronFireGate.withLock {
            repo.setEnabled(jobId, true)
            if (!isRunning(jobId)) rearmById(jobId)
        }
        return true
    }

    /** Arm the work for [job]'s [nextRun]; no row write, so the caller owns that decision. */
    private suspend fun enqueue(job: ScheduledJobEntity, nextRun: Long, nowMs: Long): Operation {
        // The stored nextRunAtMs stays the NOMINAL schedule; the pause
        // and quiet-hours gates only push the actual enqueue out.
        val quiet = quietHoursProvider()
        val delayMs = effectiveRunDelayMs(
            nextRunMs = nextRun,
            nowMs = nowMs,
            pausedUntilMs = pauseUntilProvider(),
            quietStartHour = quiet?.first,
            quietEndHour = quiet?.second,
            scheduleType = job.scheduleType,
        )
        val req = OneTimeWorkRequestBuilder<CronJobWorker>()
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            .setConstraints(constraintsFor(job.mode))
            .setInputData(Data.Builder().putString(CronJobWorker.KEY_JOB_ID, job.id).build())
            .build()
        val operation = wm.enqueueUniqueWork(workNameFor(job.id), ExistingWorkPolicy.REPLACE, req)
        // The fire ALSO gets an exact alarm so Doze cannot slide it
        // by hours (a daily brief arrived late). The WorkManager request above stays armed as
        // the fallback (replay guard suppresses a duplicate slot). Only jobs that fire hourly
        // or less often: an exact wake-up every few minutes is battery-hostile.
        val fireAtMs = nowMs + delayMs
        val cadenceMs = if (job.scheduleType == "once") null else nextRunMs(job, nextRun + 1)?.minus(nextRun)
        if (ExactAlarmScheduler.shouldUseExactAlarm(fireAtMs, nowMs, cadenceMs)) {
            ExactAlarmScheduler.schedule(context, job.id, fireAtMs)
        } else {
            // A previously armed alarm for an edited/rescheduled job must not fire the OLD time.
            ExactAlarmScheduler.cancel(context, job.id)
        }
        return operation
    }

    /**
     * Exact-alarm wake-up: run the NORMAL (non-manual) fire for this
     * job now.
     *
     * It shares the unique work name with the WorkManager fallback armed by [schedule]. A fire
     * that is already RUNNING (WorkManager woke first) is left alone: replacing it cancelled the
     * in-flight generation. Otherwise the immediate request REPLACEs the fallback that is still
     * waiting for its delay. KEEP used to drop the alarm's request in exactly that case, which
     * is every case, so the "exact" job only fired when the inexact fallback got round to it.
     * The check and the replace happen under [cronFireGate] (see there).
     *
     * An alarm is armed no earlier than the row's next run, so a row that already points at a
     * later moment means this alarm's slot ran (WorkManager got there first) and was re-armed:
     * the late alarm leaves the next slot's request alone instead of firing it early.
     */
    suspend fun triggerNaturalFireNow(jobId: String) {
        cronFireGate.withLock {
            if (isRunning(jobId)) return
            val job = repo.getById(jobId)
            if ((job?.nextRunAtMs ?: Long.MIN_VALUE) > System.currentTimeMillis() + LATE_ALARM_GRACE_MS) return
            val req = OneTimeWorkRequestBuilder<CronJobWorker>()
                .setInitialDelay(0L, TimeUnit.MILLISECONDS)
                // The exact alarm already woke the app: run now, not when standby lets ordinary
                // work through (out of expedited quota it runs as ordinary work, as before).
                .setExpedited(androidx.work.OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setConstraints(constraintsFor(job?.mode))
                .setInputData(Data.Builder().putString(CronJobWorker.KEY_JOB_ID, jobId).build())
                .build()
            awaitApplied(wm.enqueueUniqueWork(workNameFor(jobId), ExistingWorkPolicy.REPLACE, req))
        }
    }

    /** True while the job's natural fire is executing. A blocking WorkManager read, so off the main thread. */
    private suspend fun isRunning(jobId: String): Boolean = withContext(Dispatchers.IO) {
        wm.getWorkInfosForUniqueWork(workNameFor(jobId)).get().any { it.state == WorkInfo.State.RUNNING }
    }

    /**
     * Waits until WorkManager has applied [operation], so a fire it replaced has been told to
     * stop before [cronFireGate] opens. A blocking read, so off the main thread. A failed
     * enqueue is logged; the callers never saw it before either.
     */
    private suspend fun awaitApplied(operation: Operation) {
        withContext(Dispatchers.IO) {
            try {
                operation.result.get()
            } catch (e: ExecutionException) {
                android.util.Log.w("CronJobScheduler", "work enqueue failed", e)
            }
        }
    }

    /**
     * Trigger a manual fire (trigger_job_now). Distinct work name from the regular schedule
     * + sets KEY_MANUAL=true so the worker skips lastRunAtMs / runs_so_far bumps. Manual
     * fires are bonus — they don't disturb the regular schedule's accounting.
     *
     * [ownerAsked]: he tapped Run now or Retry himself, so the job runs even when it is off (and
     * stays off). The model's trigger_job_now and another app's RUN_JOB leave it false.
     */
    suspend fun triggerNow(jobId: String, ownerAsked: Boolean = false) {
        val req = OneTimeWorkRequestBuilder<CronJobWorker>()
            .setInitialDelay(0L, TimeUnit.MILLISECONDS)
            .setInputData(Data.Builder()
                .putString(CronJobWorker.KEY_JOB_ID, jobId)
                .putBoolean(CronJobWorker.KEY_MANUAL, true)
                .putBoolean(CronJobWorker.KEY_OWNER_ASKED, ownerAsked)
                .build())
            .build()
        // KEEP: a second Run now while one is queued or running used to replace (cancel) it.
        wm.enqueueUniqueWork(manualWorkNameFor(jobId), ExistingWorkPolicy.KEEP, req)
    }

    /**
     * Resume a parked run after the user approved the blocked tool. The
     * resume is a manual-shaped fire (no schedule accounting) with the approval id riding
     * along so the worker reuses the parked conversation and grants the tool. He asked for it, so
     * it runs even when the job is off (a one-time job is, once it has parked).
     */
    fun triggerApprovalResume(jobId: String, approvalId: String) {
        val req = OneTimeWorkRequestBuilder<CronJobWorker>()
            .setInitialDelay(0L, TimeUnit.MILLISECONDS)
            .setInputData(Data.Builder()
                .putString(CronJobWorker.KEY_JOB_ID, jobId)
                .putBoolean(CronJobWorker.KEY_MANUAL, true)
                .putBoolean(CronJobWorker.KEY_OWNER_ASKED, true)
                .putString(CronJobWorker.KEY_APPROVAL_RESUME, approvalId)
                .build())
            // While another fire of the job runs it tries again, after 30 seconds, then 60, 90 and so on
            // (each wait is longer than the last).
            .setBackoffCriteria(androidx.work.BackoffPolicy.LINEAR, 30L, TimeUnit.SECONDS)
            .build()
        // Queued after a manual fire still running, never instead of it.
        wm.enqueueUniqueWork(manualWorkNameFor(jobId), ExistingWorkPolicy.APPEND_OR_REPLACE, req)
    }

    /**
     * The one delayed retry of a natural fire that failed on the provider or the network. It has
     * its own work name, so the regular schedule is untouched, and carries the slot it repeats.
     * It is an ordinary fire otherwise: the pause, quiet hours and the caps still apply.
     */
    fun scheduleRetry(jobId: String, mode: String?, slotMs: Long, delayMs: Long) {
        val req = OneTimeWorkRequestBuilder<CronJobWorker>()
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            .setConstraints(constraintsFor(mode))
            .setInputData(Data.Builder()
                .putString(CronJobWorker.KEY_JOB_ID, jobId)
                .putLong(CronJobWorker.KEY_RETRY_SLOT, slotMs)
                .build())
            .build()
        wm.enqueueUniqueWork(retryWorkNameFor(jobId), ExistingWorkPolicy.REPLACE, req)
    }

    /** He turned the job off, deleted it or stopped its run: everything of it goes. */
    fun cancel(jobId: String) {
        cancelSchedule(jobId)
        // The manual fire has its own unique work name;
        // cancelling the job must stop it too (it used to survive and fire anyway).
        wm.cancelUniqueWork(manualWorkNameFor(jobId))
    }

    /** The job will not fire by itself any more. A run he asked for (Run now, Retry, Approve) stays. */
    private fun cancelSchedule(jobId: String) {
        wm.cancelUniqueWork(workNameFor(jobId))
        // A pending retry of a failed fire has its own name.
        wm.cancelUniqueWork(retryWorkNameFor(jobId))
        // P1.3.2 - disarm any exact alarm for this job (delete/disable/edit paths).
        ExactAlarmScheduler.cancel(context, jobId)
    }

    /**
     * Re-arm every enabled job against the current clock and gates (clock or timezone change,
     * resume after a pause) without cancelling a fire that is running. One bad row must not stop
     * the rest.
     */
    suspend fun rearmAllEnabled() {
        for (job in repo.getEnabled()) {
            runCatching { schedule(job, replaceRunning = false) }
                .onFailure { android.util.Log.w("CronJobScheduler", "re-arm failed for ${job.id}", it) }
        }
    }

    private fun workNameFor(jobId: String) = "cron_job_$jobId"

    // A model run with no connection only fails ("offline"); it waits for the network instead.
    private fun constraintsFor(mode: String?): Constraints =
        if (mode == "llm") Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build() else Constraints.NONE
    private fun manualWorkNameFor(jobId: String) = "cron_job_${jobId}_manual"
    private fun retryWorkNameFor(jobId: String) = "cron_job_${jobId}_retry"

    companion object {
        /**
         * Compute the next fire time given [nowMs]. Returns null if the job will never
         * fire again (disabled, max_runs reached, end_at past, once already fired).
         *
         * Pure function — no side effects, no Room access. Lives in the companion so
         * tests + the boot receiver can call it without instantiating a scheduler.
         */
        fun nextRunMs(job: ScheduledJobEntity, nowMs: Long): Long? {
            if (!job.enabled) return null
            if (effectiveMaxRuns(job.maxRuns)?.let { job.runsSoFar >= it } == true) return null
            if (job.endAtUnixMs != null && nowMs > job.endAtUnixMs) return null

            return when (job.scheduleType) {
                "once" -> {
                    val at = job.atUnixMs ?: return null
                    if (job.lastRunAtMs != null) null else at
                }
                "cron" -> {
                    val expr = job.cronExpression ?: return null
                    val zone = job.timezone?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: ZoneId.systemDefault()
                    val cron = CronExpressionParser.parse(expr).getOrNull() ?: return null
                    val basisMs = max(nowMs, job.startAtUnixMs ?: 0L) - 1L
                    val basisZdt = Instant.ofEpochMilli(basisMs).atZone(zone)
                    val nextZdt = CronExpressionParser.nextExecution(cron, basisZdt) ?: return null
                    val next = nextZdt.toInstant().toEpochMilli()
                    if (job.endAtUnixMs != null && next > job.endAtUnixMs) null else next
                }
                else -> null
            }
        }

        /**
         * Pure. Decides what to persist when [nextRunMs] returned null (schedule() is about
         * to [cancel] the job's WorkManager work). A null next-run means the job can never
         * fire again for ANY reason: disabled, max_runs reached, end_at past, a "once" job
         * that already fired, or an unparseable cron expression (validation was tightened
         * after some rows may have been persisted with e.g. an out-of-range "@every 90m").
         * The old version left `enabled=true` for every reason except unparseable, which
         * produced zombie rows the UI showed as ON while "Next run: unscheduled" - reachable
         * through the resume/enable paths and the end_at worker tail.
         * Disable on every terminal reason; re-enabling is an explicit edit, which
         * re-validates the schedule.
         */
        internal fun terminalJobUpdate(job: ScheduledJobEntity): ScheduledJobEntity =
            job.copy(nextRunAtMs = null, enabled = false)
    }
}
