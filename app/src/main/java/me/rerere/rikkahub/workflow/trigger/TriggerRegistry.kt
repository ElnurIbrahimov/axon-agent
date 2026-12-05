package me.rerere.rikkahub.workflow.trigger

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.workflow.model.TriggerSpec
import me.rerere.rikkahub.workflow.model.WorkflowDefinition
import me.rerere.rikkahub.workflow.repository.WorkflowRepository

/**
 * Phase 12 — orchestrates all trigger families.
 *
 * Lifecycle:
 *  - At app start, [start] is called. It subscribes to the workflow repository's enabled-set
 *    and, on every change, drives [resync] which buckets workflows by family and asks each
 *    family to reconcile its registration state.
 *  - When a trigger fires, the family calls [TriggerFireCallback], which forwards to the
 *    workflow engine's `fire(workflowId, spec)`.
 *
 * Battery hygiene:
 *  - Each family registers/unregisters its underlying receiver based on whether any enabled
 *    workflow uses that family. Zero enabled workflows → no receivers from this feature.
 *
 * Diagnostics:
 *  - [enabledFamilyNames] returns the live family count, used by an acceptance check
 *    ("no broadcast receivers from this feature are registered with zero enabled workflows").
 */
class TriggerRegistry(
    private val context: Context,
    private val appScope: AppScope,
    private val workflowRepository: WorkflowRepository,
    settingsStore: me.rerere.rikkahub.data.datastore.SettingsStore,
    providerManager: me.rerere.ai.provider.ProviderManager,
) {

    private val triggerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val syncMutex = Mutex()

    /** Engine wires this in via [setEngineCallback] before [start]. */
    @Volatile private var engineFire: TriggerFireCallback? = null

    /**
     * Completes after the first successful resync has installed the family
     * callbacks. WorkManager can wake this process before [start]'s debounced flow has
     * emitted, and a cold-start fire used to be silently dropped in that window (the
     * family's `fireCallback` was still null). WM entry points await this (bounded).
     */
    private val firstResyncDone = kotlinx.coroutines.CompletableDeferred<Unit>()

    /** Awaited by the WM fire paths; callers bound it with a timeout. */
    suspend fun awaitReady() {
        firstResyncDone.await()
    }

    private val wifi = WifiTriggerFamily(context, triggerScope)
    private val bluetooth = BluetoothTriggerFamily(context, triggerScope)
    private val headphones = HeadphoneTriggerFamily(context, triggerScope)
    private val power = PowerTriggerFamily(context, triggerScope)
    private val screen = ScreenTriggerFamily(context, triggerScope)
    private val battery = BatteryTriggerFamily(context, triggerScope)
    private val timeCron = TimeCronTriggerFamily(context, triggerScope)
    private val calendarSoon = CalendarSoonTriggerFamily(context, triggerScope)
    private val geofence = GeofenceTriggerFamily(context, triggerScope)
    private val appForeground = AppForegroundTriggerFamily(triggerScope)
    private val notification = NotificationTriggerFamily(
        triggerScope,
        NotificationConditionEvaluatorImpl(settingsStore, providerManager, ::notifyFilterUnavailable),
    )
    private val boot = BootTriggerFamily(triggerScope)
    private val manual = ManualTriggerFamily()

    private val webWatch = WebWatchTriggerFamily(context, triggerScope)

    private val families: List<WorkflowTriggerFamily> = listOf(
        wifi, bluetooth, headphones, power, screen, battery, timeCron, calendarSoon, geofence,
        appForeground, notification, boot, manual, webWatch,
    )

    fun setEngineCallback(callback: TriggerFireCallback) {
        engineFire = callback
        WorkflowBootDispatcher.bind(boot)
    }

    /** Start observing workflows. Idempotent — a second call is ignored. */
    @Volatile private var started = false
    @OptIn(FlowPreview::class)
    fun start() {
        if (started) return
        started = true
        appScope.launch(Dispatchers.IO) {
            workflowRepository.observeAll()
                .map { loaded -> loaded.filter { it.entity.enabled }.map { it.definition } }
                .distinctUntilChanged()
                // 500 ms quiet window so a burst of edits in the workflow editor (10 rapid
                // toggles, drag-to-reorder, paste-to-edit) coalesces into a single resync
                // instead of paying 10 × (12 trigger families × register/unregister) of
                // receiver churn. The first toggle to enable a previously-zero family
                // still pays a one-off 500 ms latency before the receiver is live, which
                // is well below user-perceptible and well above the OS broadcast delay.
                .debounce(RESYNC_DEBOUNCE_MS)
                .onEach { resync(it) }
                .collect { /* drained via onEach */ }
        }
    }

    /** Re-bucket workflows and ask each family to reconcile. */
    suspend fun resync(enabled: List<WorkflowDefinition>): Unit = syncMutex.withLock {
        val fire = engineFire ?: return@withLock
        for (family in families) {
            val matching = enabled.filter { family.handles(it.trigger) }
            runCatching { family.sync(matching, fire) }.onFailure {
                Log.w(TAG, "resync failed for family=${family.name}", it)
            }
        }
        // First successful resync unblocks the WM entry points.
        firstResyncDone.complete(Unit)
        // Tell AppForegroundDispatcher whether any workflow currently needs foreground-app
        // state — if zero, the accessibility service can short-circuit the volatile write on
        // every TYPE_WINDOW_STATE_CHANGED event (heavy fan-in). Counts:
        //  - workflows with app_launched / app_closed triggers
        //  - workflows whose conditions reference foreground_app_is / foreground_app_in
        val foregroundConsumerCount = enabled.count { wf ->
            wf.trigger is me.rerere.rikkahub.workflow.model.TriggerSpec.AppLaunched
                || wf.trigger is me.rerere.rikkahub.workflow.model.TriggerSpec.AppClosed
                || wf.conditions.any {
                    it is me.rerere.rikkahub.workflow.model.ConditionSpec.ForegroundAppIs
                        || it is me.rerere.rikkahub.workflow.model.ConditionSpec.ForegroundAppIn
                }
        }
        me.rerere.rikkahub.workflow.trigger.AppForegroundDispatcher
            .setForegroundConsumerCount(foregroundConsumerCount)
    }

    /**
     * Called by [WorkflowTimeCronWorker] when its scheduled time arrives.
     * WorkManager can wake this process before [start]'s debounced flow has
     * run its first resync; wait (bounded) so a cold-start fire is not silently dropped
     * by the family's still-null callback.
     */
    /** Re-arms the wall-clock workflows after a clock or time zone change. */
    suspend fun rearmTimeTriggers() {
        kotlinx.coroutines.withTimeoutOrNull(TRIGGER_READY_TIMEOUT_MS) { awaitReady() }
        timeCron.rearmWallClock()
    }

    suspend fun fireFromTimeCronWorker(workflowId: String) {
        // withTimeoutOrNull rather than a catch-all: the worker's own cancellation must propagate.
        kotlinx.coroutines.withTimeoutOrNull(TRIGGER_READY_TIMEOUT_MS) { awaitReady() }
        timeCron.onWorkerFired(workflowId)
    }

    /** Called by [WorkflowCalendarSoonWorker] on each 15-minute scan. */
    suspend fun fireFromCalendarWorker(workflowId: String) {
        kotlinx.coroutines.withTimeoutOrNull(TRIGGER_READY_TIMEOUT_MS) { awaitReady() }
        calendarSoon.onWorkerFired(workflowId)
    }

    suspend fun shutdown() {
        for (family in families) runCatching { family.shutdown() }
        triggerScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }

    /** The smart filter now treats "cannot judge" as no match, so say once that it is off. */
    private fun notifyFilterUnavailable(reason: String) {
        runCatching {
            val nm = context.getSystemService(android.app.NotificationManager::class.java)
            if (nm.getNotificationChannel(WORKFLOW_RUNS_CHANNEL) == null) {
                nm.createNotificationChannel(
                    android.app.NotificationChannel(
                        WORKFLOW_RUNS_CHANNEL,
                        "Workflow runs",
                        android.app.NotificationManager.IMPORTANCE_DEFAULT,
                    ),
                )
            }
            me.rerere.rikkahub.utils.NotificationUtil.notify(context, WORKFLOW_RUNS_CHANNEL, FILTER_UNAVAILABLE_NOTIFICATION_ID) {
                title = context.getString(me.rerere.rikkahub.R.string.workflow_filter_unavailable_title)
                content = context.getString(me.rerere.rikkahub.R.string.workflow_filter_unavailable_body, reason)
                autoCancel = true
            }
        }.onFailure { Log.w(TAG, "filter-unavailable notice skipped", it) }
    }

    /** For diagnostics / tests. */
    fun debugFamilyState(): Map<String, Boolean> = families.associate { it.name to (it.handles(TriggerSpec.Manual)) }

    companion object {
        private const val TAG = "WorkflowTrigger"
        private const val RESYNC_DEBOUNCE_MS = 500L
        private const val WORKFLOW_RUNS_CHANNEL = "workflow_runs"
        private const val FILTER_UNAVAILABLE_NOTIFICATION_ID = me.rerere.rikkahub.utils.NotificationIds.TRIGGER_FILTER_UNAVAILABLE

        /** Bound for awaiting the first resync from a WM wakeup. */
        private const val TRIGGER_READY_TIMEOUT_MS = 10_000L
    }
}
