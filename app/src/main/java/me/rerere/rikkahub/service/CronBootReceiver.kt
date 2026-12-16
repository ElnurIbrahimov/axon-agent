package me.rerere.rikkahub.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.work.BackoffPolicy
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import me.rerere.rikkahub.bootRestoreGate
import me.rerere.rikkahub.data.db.entity.ScheduledJobRunEntity
import me.rerere.rikkahub.data.repository.ScheduledJobRepository
import me.rerere.rikkahub.data.repository.ScheduledJobRunRepository
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/**
 * Re-schedules every enabled cron job after device reboot or app upgrade. Also:
 *  - applies catchup policy for windows missed during downtime
 *  - flips stranded run rows via [CronRunSweep] (shared with the app-start sweep, so a
 *    plain force-stop is healed too, not just boot/upgrade)
 */
class CronBootReceiver : BroadcastReceiver(), KoinComponent {

    private val scheduler: CronJobScheduler by inject()
    private val repo: ScheduledJobRepository by inject()
    private val runRepo: ScheduledJobRunRepository by inject()
    private val telegramPrefs: me.rerere.rikkahub.data.telegram.TelegramBotPreferences by inject()
    private val agentRunBootRecovery: me.rerere.rikkahub.data.agentrun.AgentRunBootRecovery by inject()
    private val triggerRegistry: me.rerere.rikkahub.workflow.trigger.TriggerRegistry by inject()
    private val commitmentDao: me.rerere.rikkahub.data.db.dao.CommitmentDao by inject()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        // QUICKBOOT_POWERON was dropped from the filter: it is not a
        // protected broadcast, so any app could replay the boot path (workflow dispatch,
        // bot restart, run sweep) on demand. TIMEZONE_CHANGED / TIME_SET are protected
        // system broadcasts (safe to accept) and re-arm schedules ONLY.
        val isClockChange = action == Intent.ACTION_TIMEZONE_CHANGED ||
            action == "android.intent.action.TIME_SET"
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED && !isClockChange) return
        if (isClockChange) {
            // Cron windows are wall-clock: after a zone/dst/time change
            // every enabled job is re-armed against the new clock. No catchup here - a
            // timezone hop is not downtime and must not replay missed windows.
            val pending = goAsync()
            scope.launch {
                try {
                    bootRestoreGate.await()
                    // A schema hole (e.g. a restore missing a column) must
                    // degrade to "cron stays stale this boot", never an uncaught crash
                    // loop in this receiver.
                    // A fire running across the clock change keeps running; its tail re-arms.
                    runCatching { scheduler.rearmAllEnabled() }
                        .onFailure { android.util.Log.w("CronBootReceiver", "clock-change re-arm failed", it) }
                    // Workflows at a time of day were armed against the old clock too.
                    runCatching { triggerRegistry.rearmTimeTriggers() }
                        .onFailure { android.util.Log.w("CronBootReceiver", "clock-change workflow re-arm failed", it) }
                    // Dated to-dos ring at a wall-clock time too.
                    runCatching { rearmCommitmentDueAlarms(context, commitmentDao) }
                        .onFailure { android.util.Log.w("CronBootReceiver", "clock-change to-do re-arm failed", it) }
                } finally {
                    pending.finish()
                }
            }
            return
        }
        val pending = goAsync()
        scope.launch {
            try {
                // Wait for a staged restore install before touching the
                // jobs DB / telegram prefs.
                bootRestoreGate.await()
                // Shared sweep (also runs at every app start now - boot/upgrade alone
                // missed a plain force-stop with no reboot). L10 10-BG-03 - passing the
                // process start heals rows killed by a previous process immediately.
                // Guard the sweep + the catchup read: repo.getEnabled()/
                // getById throw on a restored DB missing a mapped column, and an uncaught
                // throw here crashes every boot (the P1 this fix closes).
                runCatching {
                    CronRunSweep.sweepAndNotify(
                        context = context,
                        runRepo = runRepo,
                        repo = repo,
                        processStartMs = (context.applicationContext as? me.rerere.rikkahub.AxonApp)?.processStartMs,
                    )
                }.onFailure { android.util.Log.w("CronBootReceiver", "run sweep failed", it) }
                // L10-BG-04 - the unified run ledger's boot recovery used to run only in the
                // launch sweep; a reboot needs it at boot so wedged AgentRuns heal before any
                // consumer reads them.
                runCatching { agentRunBootRecovery.runRecovery() }
                    .onFailure { android.util.Log.w("CronBootReceiver", "agent-run boot recovery failed", it) }
                runCatching { BootCatchup(repo, runRepo, scheduler).applyCatchupAndSchedule(context) }
                    .onFailure { android.util.Log.w("CronBootReceiver", "catchup+schedule failed; cron may be stale this boot", it) }
                // A reboot (or an update) cleared the to-dos' own rings: arm the next day's again.
                runCatching { rearmCommitmentDueAlarms(context, commitmentDao) }
                    .onFailure { android.util.Log.w("CronBootReceiver", "to-do re-arm failed; the hourly pass is the backstop", it) }

                // Re-start Telegram bot if it was enabled (existing behavior) AND
                // re-arm the periodic health probe. Both are idempotent — the probe uses
                // ExistingPeriodicWorkPolicy.KEEP so re-arming on every boot is harmless.
                val cfg = try { telegramPrefs.current() } catch (_: Throwable) { null }
                if (cfg != null && cfg.isUsable) {
                    // Guarded like AxonApp.startTelegramBotIfEnabled: a refused background
                    // service start (boot exemption window passed, battery exemption revoked)
                    // used to throw out of this scope, crash the process at boot, send the next
                    // launch to Safe Mode and skip the boot workflows below.
                    runCatching { me.rerere.rikkahub.service.TelegramBotService.start(context) }
                        .onFailure { android.util.Log.w("CronBootReceiver", "Telegram bot start at boot refused", it) }
                    runCatching { me.rerere.rikkahub.service.TelegramBotHealthWorker.schedule(context) }
                        .onFailure { android.util.Log.w("CronBootReceiver", "Telegram health probe schedule failed", it) }
                }

                // Places log: a reboot or an update drops the location request; re-request it
                // when the switch is on (no-op otherwise).
                try {
                    me.rerere.rikkahub.data.phone.PlaceVisitTracker.resumeIfEnabled(context, onlyIfMissing = false)
                } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    android.util.Log.w("CronBootReceiver", "places log restart at boot failed", e)
                }

                // Phase 12 — fire any boot-completed workflows. The dispatcher reads them from
                // the repository itself, so it does not wait on the trigger registry's start.
                // Only on BOOT_COMPLETED: an app update is not a boot.
                if (action == Intent.ACTION_BOOT_COMPLETED) {
                    try {
                        me.rerere.rikkahub.workflow.trigger.WorkflowBootDispatcher.onBoot()
                    } catch (e: Exception) {
                        android.util.Log.w("CronBootReceiver", "boot workflow dispatch failed", e)
                    }
                }
            } finally {
                pending.finish()
            }
        }
    }
}

/**
 * The boot path's catch-up: plans each enabled job's missed windows, enqueues the catch-up fires,
 * records the skipped ones and arms the next regular fire. Its own class so a scenario test can run
 * it against a real WorkManager and database (the receiver itself needs the whole app graph).
 */
internal class BootCatchup(
    private val repo: ScheduledJobRepository,
    private val runRepo: ScheduledJobRunRepository,
    private val scheduler: CronJobScheduler,
) {
    suspend fun applyCatchupAndSchedule(context: Context) {
        val nowMs = System.currentTimeMillis()
        val wm = WorkManager.getInstance(context)
        // Catch-ups are spread 30 s apart: a phone off overnight woke every missed job at once.
        var fires = 0
        for (job in repo.getEnabled()) {
            // One corrupt row must not skip every later job. The outer
            // runCatching only logs once and leaves cron stale for the whole boot.
            try {
                fires += planAndScheduleJob(job, nowMs, wm, staggerMs = fires * CATCHUP_STAGGER_MS)
            } catch (t: Throwable) {
                android.util.Log.w("CronBootReceiver", "catchup+schedule failed for job ${job.id}", t)
            }
        }
    }

    private suspend fun planAndScheduleJob(
        job: me.rerere.rikkahub.data.db.entity.ScheduledJobEntity,
        nowMs: Long,
        wm: WorkManager,
        staggerMs: Long,
    ): Int {
            // Compute catchup plan based on the job's last fire vs now. A deliberate skip counts
            // too: a quiet-hours or paused skip writes its row without moving lastRunAtMs.
            val lastSkippedSlotMs = runCatching { runRepo.latestSkippedSlotMs(job.id) }
                .onFailure { android.util.Log.w("CronBootReceiver", "skipped-slot read failed for job ${job.id}", it) }
                .getOrNull()
            val plan = CatchupPlanner.plan(job, lastRunMs = job.lastRunAtMs, nowMs = nowMs, lastSkippedSlotMs = lastSkippedSlotMs)

            // Enqueue catchup fires FIRST, then write skipped rows.
            // Write-order matters: if the process dies between enqueue and DB write,
            // no orphan skipped_catchup rows exist for fires that never had a chance.
            for ((idx, delayMs) in plan.fireDelaysMs.withIndex()) {
                val req = OneTimeWorkRequestBuilder<CronJobWorker>()
                    .setInitialDelay(delayMs + staggerMs + idx * CATCHUP_STAGGER_MS, TimeUnit.MILLISECONDS)
                    // The same network need as the job's natural fire: an LLM catch-up without
                    // a connection only failed.
                    .setConstraints(catchupConstraints(job.mode))
                    // The worker may return
                    // Result.retry() when a running twin holds the job's tracker; LINEAR
                    // 30 s bounds how long a catchup waits for its turn.
                    .setBackoffCriteria(BackoffPolicy.LINEAR, 30L, TimeUnit.SECONDS)
                    .setInputData(Data.Builder()
                        .putString(CronJobWorker.KEY_JOB_ID, job.id)
                        // Stamp the slot captured BEFORE scheduler.schedule
                        // rewrites nextRunAtMs below; the worker uses it instead of the
                        // (possibly rewritten) future value.
                        .putBoolean(CronJobWorker.KEY_CATCHUP, true)
                        // Each fire carries its OWN
                        // missed-window slot; a single shared stamp made fires #2..N look
                        // like replays of fire #1 to the replay guard and get dropped.
                        // Fallback keeps the historic stamp for slotless plans.
                        .putLong(
                            CronJobWorker.KEY_CATCHUP_SLOT,
                            plan.fireSlotsMs.getOrNull(idx) ?: (job.nextRunAtMs ?: nowMs),
                        )
                        .build())
                    .build()
                // Each catchup fire gets a distinct unique work name so they don't
                // REPLACE-cancel each other.
                wm.enqueueUniqueWork(
                    "cron_job_${job.id}_catchup_$idx",
                    ExistingWorkPolicy.REPLACE, req
                )
            }

            // Record skipped_catchup rows for windows we deliberately drop (after enqueue).
            for (i in 0 until plan.skippedCatchupCount) {
                runRepo.insert(ScheduledJobRunEntity(
                    id = kotlin.uuid.Uuid.random().toString(),
                    jobId = job.id,
                    mode = job.mode,
                    scheduledAtMs = nowMs,                  // we don't reconstruct each missed window's exact time
                    startedAtMs = nowMs,
                    finishedAtMs = nowMs,
                    outcome = "skipped_catchup",
                    conversationId = null,
                    errorMessage = null,
                ))
            }

            // Schedule the next REGULAR fire (does not interfere with catchups above).
            // A past-due unfired ONE-SHOT used to be double-fired
            // here: the catchup enqueue above already owns its fire, and nextRunMs returns
            // the PAST window for an unfired once, so the regular schedule enqueued a
            // second worker for the same moment (one row landed as concurrent_skip).
            // A fire WorkManager already restarted keeps running; its own tail re-arms.
            if (!(job.scheduleType == "once" && plan.fireDelaysMs.isNotEmpty())) {
                scheduler.schedule(job, replaceRunning = false)
            }
            return plan.fireDelaysMs.size
    }
}

/** Spacing between boot catch-up fires. */
internal const val CATCHUP_STAGGER_MS = 30_000L

/** A catch-up fire needs what the job's natural fire needs: a connection for an LLM job. */
internal fun catchupConstraints(mode: String?): androidx.work.Constraints =
    if (mode == "llm") {
        androidx.work.Constraints.Builder().setRequiredNetworkType(androidx.work.NetworkType.CONNECTED).build()
    } else {
        androidx.work.Constraints.NONE
    }
