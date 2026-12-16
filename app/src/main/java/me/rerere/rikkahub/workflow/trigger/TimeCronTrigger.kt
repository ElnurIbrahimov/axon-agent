package me.rerere.rikkahub.workflow.trigger

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.workflow.model.TriggerSpec
import me.rerere.rikkahub.workflow.model.WorkflowDefinition
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.TimeUnit

/**
 * Phase 12 — time / cron family.
 *
 * Reuses WorkManager (same backend as scheduled jobs) but with workflow-scoped unique-work
 * names so one workflow's schedule doesn't collide with another's, and so unsync removes
 * exactly the disabled workflow's worker without touching anything else.
 *
 * v1 supports the time_of_day + days_of_week subset. The `cron` field is also accepted
 * (per spec — same dialect as scheduled jobs): `@every Ns` and `@hourly` map to fixed periods;
 * a time of day, `@daily`, `@weekly` and arbitrary 5-field cron run on the one-shot chain with
 * the next fire computed in the zone (DST-safe) via [me.rerere.rikkahub.service.CronExpressionParser] (shared with
 * scheduled jobs). The validator rejects anything neither path can handle.
 *
 * We use [WorkflowTimeCronWorker] (separate file) which receives the workflow id and
 * dispatches into the engine.
 */
internal class TimeCronTriggerFamily(
    private val context: Context,
    private val scope: CoroutineScope,
) : WorkflowTriggerFamily {

    override val name = "time_cron"

    @Volatile private var lastSnapshot: List<WorkflowDefinition> = emptyList()
    @Volatile private var fireCallback: TriggerFireCallback? = null

    override fun handles(spec: TriggerSpec): Boolean = spec is TriggerSpec.TimeCron

    override suspend fun sync(matching: List<WorkflowDefinition>, callback: TriggerFireCallback) {
        fireCallback = callback
        val previous = lastSnapshot.associateBy { it.id }
        val current = matching.associateBy { it.id }
        // Cancel removed
        for (id in previous.keys - current.keys) {
            cancelWork(id)
        }
        // Schedule added or changed. A workflow this process has not seen yet (a cold start,
        // or a fresh enable) keeps any work already armed under its name: replacing it on
        // every process start cancelled a fire that was running at that moment. Only a real
        // schedule change replaces the armed work.
        for ((id, wf) in current) {
            val prev = previous[id]
            when {
                prev == null -> scheduleWork(wf, replace = false)
                prev.trigger != wf.trigger -> scheduleWork(wf, replace = true)
            }
        }
        lastSnapshot = matching
    }

    override suspend fun shutdown() {
        for (wf in lastSnapshot) cancelWork(wf.id)
        lastSnapshot = emptyList()
        fireCallback = null
    }

    fun cancelWork(workflowId: String) {
        runCatching { WorkManager.getInstance(context).cancelUniqueWork(workName(workflowId)) }
            .onFailure { Log.w(TAG, "time_cron: cancel work failed for $workflowId", it) }
        me.rerere.rikkahub.service.ExactAlarmScheduler.cancelWorkflow(context, workflowId)
    }

    private fun scheduleWork(wf: WorkflowDefinition, replace: Boolean) {
        val spec = wf.trigger as? TriggerSpec.TimeCron ?: return
        val zone = spec.timezone?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: ZoneId.systemDefault()

        // Periodic path: fixed intervals only (@every of 15 minutes or more, @hourly).
        // Everything tied to the wall clock runs on the one-shot chain below.
        val periodMs = periodicMs(spec)
        if (periodMs != null) {
            val nextFireMs = computeNextFireMs(spec, zone, System.currentTimeMillis())
            val delay = (nextFireMs - System.currentTimeMillis()).coerceAtLeast(0L)
            val req = PeriodicWorkRequestBuilder<WorkflowTimeCronWorker>(periodMs, TimeUnit.MILLISECONDS)
                .setInitialDelay(delay, TimeUnit.MILLISECONDS)
                .setInputData(workDataOf(KEY_WORKFLOW_ID to wf.id))
                .setConstraints(Constraints.NONE)
                .build()
            runCatching {
                WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                    workName(wf.id),
                    if (replace) ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE else ExistingPeriodicWorkPolicy.KEEP,
                    req,
                )
            }.onFailure { Log.w(TAG, "time_cron: periodic enqueue failed for ${wf.id}", it) }
            return
        }

        // One-shot path: schedule the next fire; the worker re-enqueues itself on completion.
        val nextFireMs = computeNextFireMs(spec, zone, System.currentTimeMillis())
        val delay = (nextFireMs - System.currentTimeMillis()).coerceAtLeast(60_000L)
        val req = OneTimeWorkRequestBuilder<WorkflowTimeCronWorker>()
            .setInitialDelay(delay, TimeUnit.MILLISECONDS)
            .setInputData(workDataOf(KEY_WORKFLOW_ID to wf.id))
            .build()
        // An older build armed daily and weekly schedules as a periodic request; replace it
        // (unless it is firing right now) so it stops drifting.
        val policy = if (replace || armedAsLegacyPeriodic(wf.id)) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP
        runCatching {
            WorkManager.getInstance(context).enqueueUniqueWork(workName(wf.id), policy, req)
        }.onFailure { Log.w(TAG, "time_cron: one-shot enqueue failed for ${wf.id}", it) }
        // The one-shot is inexact (Doze can hold it back many minutes), so the slot also gets an
        // exact alarm, as scheduled jobs do; the request stays as the fallback. Not for
        // schedules more often than hourly: exact wake-ups that often cost battery.
        val cadenceMs = computeNextFireMs(spec, zone, nextFireMs) - nextFireMs
        val alarms = me.rerere.rikkahub.service.ExactAlarmScheduler
        if (!alarms.shouldUseExactAlarm(nextFireMs, System.currentTimeMillis(), cadenceMs) ||
            !alarms.scheduleWorkflow(context, wf.id, nextFireMs)
        ) {
            alarms.cancelWorkflow(context, wf.id)
        }
    }

    /**
     * After the clock or the time zone changed, every wall-clock workflow's next fire was
     * computed against the old clock: re-arm them. Fixed intervals keep their period, and a
     * fire running right now keeps running (it re-arms itself when done).
     */
    fun rearmWallClock() {
        for (wf in lastSnapshot) {
            val spec = wf.trigger as? TriggerSpec.TimeCron ?: continue
            if (periodicMs(spec) != null || isFiring(wf.id)) continue
            scheduleWork(wf, replace = true)
        }
    }

    private fun isFiring(workflowId: String): Boolean =
        runCatching { WorkManager.getInstance(context).getWorkInfosForUniqueWork(workName(workflowId)).get() }
            .onFailure { Log.w(TAG, "time_cron: could not read the armed work for $workflowId", it) }
            .getOrDefault(emptyList())
            .any { it.state == WorkInfo.State.RUNNING }

    private fun armedAsLegacyPeriodic(workflowId: String): Boolean =
        runCatching { WorkManager.getInstance(context).getWorkInfosForUniqueWork(workName(workflowId)).get() }
            .onFailure { Log.w(TAG, "time_cron: could not read the armed work for $workflowId", it) }
            .getOrDefault(emptyList())
            .any { it.periodicityInfo != null && it.state == WorkInfo.State.ENQUEUED }

    /** Internal — fires the workflow then re-enqueues if needed. Called from worker. */
    suspend fun onWorkerFired(workflowId: String) {
        // Resolve the workflow BEFORE any callback check: the old
        // `fireCallback ?: return` ran first, so a cold-start wakeup that beat
        // [TriggerRegistry]'s debounced first resync dropped the fire AND skipped the
        // one-shot re-enqueue below (the chain kept marching without ever firing).
        // TriggerRegistry.fireFromTimeCronWorker now awaits the first resync too, so a
        // still-null callback here is a genuine "engine absent" case and only logged.
        // Post-boot race fallback (unchanged): lastSnapshot may be empty right after a
        // process start, so fall back to a direct repository fetch.
        val wf = lastSnapshot.firstOrNull { it.id == workflowId }
            ?: run {
                val loaded = me.rerere.rikkahub.workflow.trigger.TimeCronWorkerHelper
                    .repositoryLookup(workflowId)
                if (loaded == null) return
                if (!loaded.entity.enabled) return
                loaded.definition
            }
        // This slot is firing: a late exact alarm for it must not fire it again.
        me.rerere.rikkahub.service.ExactAlarmScheduler.consumeWorkflowSlot(context, workflowId)
        // days_of_week gate. Time-of-day schedules run on the one-shot chain, which always arms
        // an allowed day; but a fire held back past midnight (the phone was off at its time)
        // wakes on a day that is not allowed. That fire is skipped and waits for the next
        // allowed day. It still re-arms below: returning here left the workflow with nothing
        // armed, so it stopped for good after one late wake-up.
        val spec = wf.trigger as? TriggerSpec.TimeCron
        var dayOff: DayOfWeek? = null
        if (spec != null && !spec.timeOfDay.isNullOrBlank() && spec.daysOfWeek.isNotEmpty()) {
            val zone = spec.timezone?.let { runCatching { ZoneId.of(it) }.getOrNull() }
                ?: ZoneId.systemDefault()
            val today = ZonedDateTime.now(zone).dayOfWeek
            if (today !in spec.daysOfWeek.map { isoDow(it) }) dayOff = today
        }
        val cb = fireCallback
        if (dayOff != null) {
            Log.d(TAG, "time_cron: $workflowId skipped, $dayOff not in days_of_week; it waits for its next allowed day")
        } else if (cb != null) {
            // This used to launch a detached coroutine: the worker
            // returned success in milliseconds while the workflow ran for up to
            // WORKFLOW_MAX_RUN_MS on a long-lived scope, so the FGS promotion it had just
            // taken was released with the work request and nothing kept the process alive.
            // Run the fire inline so the worker's lifetime (and its foreground service) covers
            // the run; the callback is already bounded by the engine's own run budget.
            try {
                cb.onFire(wf.id, wf.trigger)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                // The worker itself was cancelled (a schedule change replaced it, or the
                // workflow was disabled). Let it unwind: whoever cancelled it owns what is
                // armed next, so the re-enqueue below must not run.
                Log.w(TAG, "time_cron: fire cancelled for $workflowId", cancelled)
                throw cancelled
            } catch (failure: Throwable) {
                Log.w(TAG, "time_cron: fire callback failed for $workflowId", failure)
            }
        } else {
            Log.w(TAG, "time_cron: no fire callback for $workflowId; fire dropped (chain re-armed)")
        }
        // The one-shot chain re-enqueues with the next fire. This runs REGARDLESS of the
        // callback above so the chain survives a dropped fire or a day off instead of dying
        // with it.
        if ((wf.trigger as? TriggerSpec.TimeCron)?.let { periodicMs(it) } == null) {
            // This worker is still RUNNING under the same name, so KEEP would drop the next
            // link of the chain; REPLACE hands the name over to it.
            scheduleWork(wf, replace = true)
        }
    }

    companion object {
        private const val TAG = "WorkflowTrigger"
        const val KEY_WORKFLOW_ID = "workflow_id"
        fun workName(workflowId: String) = "wf_timecron_$workflowId"

        /**
         * The workflow's exact alarm went off: run its pending fire now instead of waiting for
         * the inexact request, which this replaces. A fire already running is left alone.
         *
         * The check and the replace happen under the cron fire gate, as the scheduled jobs' alarm
         * does: a fire WorkManager started between them was replaced (stopped) partway through
         * its steps. Now such a fire waits at the gate at the top of the worker and the replace
         * stops it before it has done anything.
         */
        suspend fun fireNow(context: Context, workflowId: String) {
            me.rerere.rikkahub.service.cronFireGate.withLock {
                val workManager = WorkManager.getInstance(context)
                val running = withContext(Dispatchers.IO) {
                    runCatching { workManager.getWorkInfosForUniqueWork(workName(workflowId)).get() }
                        .onFailure { Log.w(TAG, "time_cron: could not read the armed work for $workflowId", it) }
                        .getOrDefault(emptyList())
                        .any { it.state == WorkInfo.State.RUNNING }
                }
                if (running) return
                val now = OneTimeWorkRequestBuilder<WorkflowTimeCronWorker>()
                    .setInputData(workDataOf(KEY_WORKFLOW_ID to workflowId))
                    // The alarm already woke the app: run now (ordinary work when out of quota).
                    .setExpedited(androidx.work.OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                    .build()
                val operation = workManager.enqueueUniqueWork(workName(workflowId), ExistingWorkPolicy.REPLACE, now)
                // The fire it replaced has been told to stop before the gate opens.
                withContext(Dispatchers.IO) {
                    runCatching { operation.result.get() }
                        .onFailure { Log.w(TAG, "time_cron: alarm enqueue failed for $workflowId", it) }
                }
            }
        }

        /**
         * The nominal period in ms, or null for 5-field cron and sub-minute @every (the
         * validator then asks the cron parser). Daily HH:mm = 24h. @every Ns = N seconds.
         * @hourly = 1h. @daily = 24h. Only [periodicMs] decides what repeats as a periodic
         * request: a time of day (with or without days_of_week), @daily and @weekly run on
         * the one-shot chain, recomputed in the zone at every fire.
         */
        fun derivePeriodMs(spec: TriggerSpec.TimeCron): Long? {
            if (!spec.timeOfDay.isNullOrBlank()) return 24L * 60 * 60 * 1000
            val cron = spec.cron?.trim() ?: return null
            // @every Ns
            val every = Regex("^@every\\s+(\\d+)([smhd])$").find(cron)
            if (every != null) {
                val n = every.groupValues[1].toLong()
                val unit = every.groupValues[2]
                return when (unit) {
                    // Sub-minute not supported (matches CronExpressionParser's @every Ns
                    // floor) — without this, WorkflowJson.validate() treats any positive
                    // n as valid since this function never returns null for "s", and the
                    // schedule silently degrades to the one-shot path's 60s delay floor
                    // instead of surfacing a validation error at creation time.
                    "s" -> if (n < 60) null else n * 1000
                    "m" -> n * 60 * 1000
                    "h" -> n * 60 * 60 * 1000
                    "d" -> n * 24 * 60 * 60 * 1000
                    else -> null
                }
            }
            return when (cron) {
                "@hourly" -> 60L * 60 * 1000
                "@daily", "@midnight" -> 24L * 60 * 60 * 1000
                "@weekly" -> 7L * 24 * 60 * 60 * 1000
                else -> null  // 5-field cron — fall back to one-shot
            }
        }

        /**
         * The repeat period for schedules WorkManager can repeat exactly: @every of 15 minutes
         * or more and @hourly. Null for everything tied to the wall clock (a time of day,
         * @daily, @weekly, 5-field cron) and for shorter intervals: those run on the one-shot
         * chain, recomputed in the zone at every fire. A 24-hour period drifts with WorkManager's
         * flex and keeps its UTC length across a DST change, so 09:00 became 10:00 all summer.
         */
        fun periodicMs(spec: TriggerSpec.TimeCron): Long? {
            if (!spec.timeOfDay.isNullOrBlank()) return null
            if (spec.cron?.trim() in WALL_CLOCK_MACROS) return null
            return derivePeriodMs(spec)?.takeIf { it >= 15 * 60 * 1000L }
        }

        private val WALL_CLOCK_MACROS = setOf("@daily", "@midnight", "@weekly")

        /** Compute the next fire time. For unsupported cron forms, returns now+15 min. */
        fun computeNextFireMs(spec: TriggerSpec.TimeCron, zone: ZoneId, nowMs: Long): Long {
            val now = ZonedDateTime.ofInstant(java.time.Instant.ofEpochMilli(nowMs), zone)
            // time_of_day + optional days_of_week
            if (!spec.timeOfDay.isNullOrBlank()) {
                val (h, m) = spec.timeOfDay.split(":").let { it[0].toInt() to it[1].toInt() }
                var candidate = now.toLocalDate().atTime(LocalTime.of(h, m)).atZone(zone)
                if (!candidate.isAfter(now)) candidate = candidate.plusDays(1)
                if (spec.daysOfWeek.isNotEmpty()) {
                    val allowed = spec.daysOfWeek.map { isoDow(it) }.toSet()
                    var hops = 0
                    while (candidate.dayOfWeek !in allowed && hops < 8) {
                        candidate = candidate.plusDays(1); hops++
                    }
                }
                return candidate.toInstant().toEpochMilli()
            }
            // @daily / @weekly: the next local midnight (Sunday for @weekly), like cron.
            when (spec.cron?.trim()) {
                "@daily", "@midnight" -> return now.toLocalDate().plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
                "@weekly" -> {
                    var day = now.toLocalDate().plusDays(1)
                    while (day.dayOfWeek != DayOfWeek.SUNDAY) day = day.plusDays(1)
                    return day.atStartOfDay(zone).toInstant().toEpochMilli()
                }
            }
            // @every Ns
            derivePeriodMs(spec)?.let { return nowMs + it }
            // 5-field cron: compute the exact next execution via the shared parser
            // (same dialect as scheduled jobs). Without this, "0 9 * * 1" style
            // expressions silently degraded to hourly fires.
            spec.cron?.trim()?.takeIf { it.isNotBlank() }?.let { cron ->
                me.rerere.rikkahub.service.CronExpressionParser.parse(cron).getOrNull()?.let { parsed ->
                    me.rerere.rikkahub.service.CronExpressionParser.nextExecution(parsed, now)
                        ?.let { return it.toInstant().toEpochMilli() }
                }
            }
            // Fallback for unsupported cron — fire roughly hourly so the user gets
            // something useful even with an exotic schedule. Worker will re-evaluate.
            return nowMs + 60L * 60 * 1000
        }

        private fun isoDow(iso: Int): DayOfWeek = when (iso) {
            1 -> DayOfWeek.MONDAY; 2 -> DayOfWeek.TUESDAY; 3 -> DayOfWeek.WEDNESDAY
            4 -> DayOfWeek.THURSDAY; 5 -> DayOfWeek.FRIDAY; 6 -> DayOfWeek.SATURDAY
            else -> DayOfWeek.SUNDAY
        }
    }
}
