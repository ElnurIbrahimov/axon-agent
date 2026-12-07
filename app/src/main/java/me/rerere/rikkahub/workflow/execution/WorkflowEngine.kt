package me.rerere.rikkahub.workflow.execution

import android.util.Log
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.Tool
import me.rerere.rikkahub.data.ai.tools.HardlineCommandGuard
import me.rerere.rikkahub.data.ai.tools.LocalTools
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.service.AgentOverlay
import me.rerere.rikkahub.service.agentOverlayStatus
import me.rerere.rikkahub.service.bringsUpAgentPill
import me.rerere.rikkahub.workflow.condition.ConditionEvaluator
import me.rerere.rikkahub.workflow.condition.ContextProvider
import me.rerere.rikkahub.workflow.model.WorkflowAction
import me.rerere.rikkahub.workflow.model.WorkflowDefinition
import me.rerere.rikkahub.workflow.model.WorkflowRunStatus
import me.rerere.rikkahub.workflow.repository.WorkflowRepository
import me.rerere.rikkahub.workflow.trigger.TriggerFireCallback
import me.rerere.rikkahub.utils.cancellableCatching
import java.time.LocalDate
import java.time.ZoneId

/**
 * Phase 12 — workflow execution engine. The single entry point for any workflow fire.
 *
 * Lifecycle of a fire (matches `headless = true` semantics from cron jobs):
 *  1. Lookup workflow + verify enabled.
 *  2. Cooldown check — `lastRunAtMs + cooldownSeconds` against now.
 *  3. Daily-cap check — counted fires (SUCCESS+FAILED) for today's local date.
 *  4. Build [WorkflowContext] — lazy on location for sunset/sunrise conditions.
 *  5. Evaluate conditions; AND-combined.
 *  6. Resolve assistant + tool list. Workflows are app-global, but actions still need a
 *     tool surface to execute against — we use the first assistant with the Workflows
 *     toggle on (the toggle gates *authoring*; runtime fallback is reasonable).
 *  7. Execute action sequence via [DirectModeActionRunner] — every action HARDLINE-checked.
 *  8. Persist run row, projected last-run state, daily counter, trim history.
 *
 * Concurrency: per-workflow mutex so two near-simultaneous fires (e.g. WiFi flicker) can't
 * race on the daily counter. Cross-workflow execution stays parallel.
 *
 * Approval semantics: HARDLINE applies in workflow context, and per-call-consent tools
 * (ToolApprovalDefaults.NO_ALWAYS_ALLOW) are refused outright — the workflow_create
 * approval is per-workflow, not per-call, so a privilege surface that must be confirmed
 * EVERY invocation (eval_javascript, browser_eval_js, mcp_add/update, skill_install_*,
 * keystore_*, nfc_write_tag, grant_directory_access) can never be reached through a
 * workflow action. For everything else, tool factories that set `needsApproval = { true }`
 * would normally pop a prompt; workflows are headless and the pre-authorisation is the
 * workflow_create approval the user already granted, so the action runner calls the
 * tool's [Tool.execute] directly (matches scheduled-jobs direct-mode behavior).
 *
 * The `Workflows` per-assistant toggle gates the seven `workflow_*` LLM tools, NOT the
 * trigger pipeline. A workflow that's been authored stays armed regardless of which
 * assistant the user is currently chatting with. Trigger dispatch is gated by the
 * workflow's own `enabled` flag.
 */
class WorkflowEngine(
    private val repository: WorkflowRepository,
    private val settingsStore: SettingsStore,
    private val contextProvider: ContextProvider,
    private val actionRunner: WorkflowActionRunner,
    /** Test seam: the tools a workflow runs with. Null resolves them from its assistant ([toolsFor]). */
    private val toolSurface: (suspend (me.rerere.rikkahub.workflow.model.WorkflowDefinition) -> List<me.rerere.ai.core.Tool>?)? = null,
    /**
     * Takes the foreground hold that keeps the process alive while a run's steps go on, and
     * returns its release. The default holds nothing. See [holdingForeground].
     */
    private val holdForeground: () -> (() -> Unit) = { {} },
) {

    /**
     * [LocalTools] is resolved lazily via Koin to break the construction cycle:
     *   - [LocalTools] constructor takes a [WorkflowEngine] (so workflow_run can fire)
     *   - [WorkflowEngine] needs [LocalTools] only at fire time (to build the action's tool surface)
     * Eager constructor injection would loop the DI graph at startup — observed as a
     * StackOverflowError on first install of Phase 12. Lazy lookup is safe because the
     * graph is fully resolved by the time `fire()` is called.
     */
    private val localTools: LocalTools by lazy {
        org.koin.java.KoinJavaComponent.getKoin().get<LocalTools>()
    }

    /**
     * Phase 24 — unified AgentRun ledger writer. Resolved lazily via Koin (same pattern as
     * [localTools] above) to keep the engine's constructor DI surface minimal — the engine
     * is shared across cron / sub-agent surfaces and a tiny lookup on the rare-fire path is
     * cheaper than threading another constructor arg through the factory. No cycle risk:
     * AgentRunRepository depends only on its DAO.
     */
    private val agentRunRepo: me.rerere.rikkahub.data.agentrun.AgentRunRepository by lazy {
        org.koin.java.KoinJavaComponent.getKoin().get<me.rerere.rikkahub.data.agentrun.AgentRunRepository>()
    }

    private val perWorkflowLocks = mutableMapOf<String, Mutex>()
    private val locksMutex = Mutex()

    private suspend fun lockFor(id: String): Mutex = locksMutex.withLock {
        perWorkflowLocks.getOrPut(id) { Mutex() }
    }

    /**
     * SOTA plan 5.1 - live run state for the Operate HUD. In-memory only: an entry is
     * published when a fire starts, updated at every step boundary, and left in place
     * with a terminal status so a watcher sees the outcome (the durable history row is
     * the record of truth).
     */
    data class LiveRun(
        val workflowId: String,
        val name: String,
        val startedAtMs: Long,
        val total: Int,
        val currentIndex: Int,
        val status: String,
        val detail: String?,
        val tools: List<String>,
    )

    private val _activeRuns = MutableStateFlow<Map<String, LiveRun>>(emptyMap())
    val activeRuns: StateFlow<Map<String, LiveRun>> = _activeRuns.asStateFlow()

    private val abortRequested = ConcurrentHashMap.newKeySet<String>()

    /**
     * Ask the running fire for [workflowId] to stop after its current step. With nothing
     * running there is nothing to stop: the flag used to wait for the next fire and abort it.
     */
    fun requestAbort(workflowId: String) {
        if (_activeRuns.value[workflowId]?.status == "running") abortRequested.add(workflowId)
    }

    /**
     * Drop the lock entry for a deleted workflow. Wired from
     * [me.rerere.rikkahub.workflow.repository.WorkflowRepository.deleteCascading] so the
     * lock map can't grow unbounded across heavy LLM-driven create/delete churn.
     */
    suspend fun forgetWorkflow(id: String) {
        locksMutex.withLock { perWorkflowLocks.remove(id) }
    }

    /**
     * Trigger callback target. The registry hands every fire here. [matchSpec] is the
     * variant that fired — used for diagnostics; the workflow's own [WorkflowDefinition.trigger]
     * is the source of truth for its semantics. A fire with a payload hands it to the steps
     * as `{{trigger.*}}`.
     */
    val triggerCallback = object : TriggerFireCallback {
        override suspend fun onFire(workflowId: String, matchSpec: me.rerere.rikkahub.workflow.model.TriggerSpec) {
            fire(workflowId)
        }

        override suspend fun onFire(
            workflowId: String,
            matchSpec: me.rerere.rikkahub.workflow.model.TriggerSpec,
            payload: kotlinx.serialization.json.JsonObject,
        ) {
            fire(workflowId, trigger = payload)
        }
    }

    /** Scheduled-job run history, for the global daily cap. Lazy for the same reason as [agentRunRepo]. */
    private val cronRunRepo: me.rerere.rikkahub.data.repository.ScheduledJobRunRepository by lazy {
        org.koin.java.KoinJavaComponent.getKoin().get<me.rerere.rikkahub.data.repository.ScheduledJobRunRepository>()
    }

    /**
     * Fire a workflow. Resolves cooldown / daily cap / conditions, then runs the action
     * sequence. Returns the resulting status — useful for `workflow_run` synchronous tool
     * call, ignored by the trigger callback path.
     *
     * [manual] marks a run the user (or the model, through workflow_run) asked for: the global
     * daily cap never holds it back.
     */
    /**
     * Fires [workflowId]. [trigger] carries the trigger's details for the steps to read as
     * `{{trigger.*}}` (a watcher passes what changed). With [waitForLock] false a run that is
     * already going is not waited for: the fire fails as busy. A chained run uses that, since
     * two workflows that run each other would otherwise each wait on the other's lock.
     */
    suspend fun fire(
        workflowId: String,
        manual: Boolean = false,
        trigger: kotlinx.serialization.json.JsonObject = kotlinx.serialization.json.JsonObject(emptyMap()),
        waitForLock: Boolean = true,
    ): FireOutcome = withContext(Dispatchers.IO) {
        val lock = lockFor(workflowId)
        if (waitForLock) return@withContext lock.withLock { fireLocked(workflowId, manual, trigger) }
        if (!lock.tryLock()) {
            val name = repository.getById(workflowId)?.entity?.name ?: workflowId
            return@withContext FireOutcome(WorkflowRunStatus.FAILED, "busy: $name is already running", "")
        }
        try {
            fireLocked(workflowId, manual, trigger)
        } finally {
            lock.unlock()
        }
    }

    /**
     * True when a fire of [workflowId] now would be skipped by its cooldown or its own daily cap,
     * so a trigger need not pay for work (a page watcher's model call) whose fire could not run.
     */
    suspend fun capOrCooldownHolds(workflowId: String): Boolean = withContext(Dispatchers.IO) {
        val loaded = repository.getById(workflowId) ?: return@withContext false
        val def = loaded.definition
        val lastActualFireMs = if (def.cooldownSeconds > 0) repository.lastActualFireAtMs(workflowId) else null
        if (CooldownGate.isWithinCooldown(def.cooldownSeconds, lastActualFireMs, System.currentTimeMillis())) {
            return@withContext true
        }
        val runsPerDay = runsPerDayCap(def) ?: return@withContext false
        val today = LocalDate.now(ZoneId.systemDefault()).toString()
        val countedToday = if (loaded.entity.runsTodayDate == today) loaded.entity.runsTodayCount else 0
        countedToday >= runsPerDay
    }

    /**
     * True while the global pause or quiet hours would hold a triggered fire back. A trigger then
     * waits with work that only matters for a fire (a page watcher's model call), and keeps the
     * change as news for when a fire can run.
     */
    suspend fun heldBack(): Boolean =
        pauseOrQuiet(settingsStore.settingsFlowRaw.first(), System.currentTimeMillis(), manual = false) != null

    /**
     * The skip the global pause or quiet hours give a fire at [nowMs], or null. A run he asks for
     * (shortcut, Run now, workflow_run) is not a background act: quiet hours let it through, the
     * pause still holds it. The same decision function cron uses, so the surfaces cannot drift.
     */
    private fun pauseOrQuiet(settings: me.rerere.rikkahub.data.datastore.Settings, nowMs: Long, manual: Boolean): WorkflowRunStatus? =
        when (
            me.rerere.rikkahub.service.automationSkipReason(
                nowMs = nowMs,
                pausedUntilMs = settings.automationsPausedUntilMs,
                quietStartHour = settings.automationQuietStartHour,
                quietEndHour = settings.automationQuietEndHour,
            )
        ) {
            me.rerere.rikkahub.service.AutomationSkip.PAUSED -> WorkflowRunStatus.SKIPPED_PAUSED
            me.rerere.rikkahub.service.AutomationSkip.QUIET -> WorkflowRunStatus.SKIPPED_QUIET.takeUnless { manual }
            null -> null
        }

    /** A workflow's own runs-a-day cap; a page watcher without one gets [WEB_WATCH_RUNS_PER_DAY]. */
    private fun runsPerDayCap(def: WorkflowDefinition): Int? = def.maxRunsPerDay
        ?: WEB_WATCH_RUNS_PER_DAY.takeIf { def.trigger is me.rerere.rikkahub.workflow.model.TriggerSpec.WebWatch }

    /**
     * A trigger that could not do its own check (a page watcher that cannot read its page or
     * has no model to weigh a change) records one FAILED run, with the usual failure
     * notification, without running any step.
     */
    suspend fun recordTriggerFailure(workflowId: String, reason: String): FireOutcome = withContext(Dispatchers.IO) {
        val loaded = repository.getById(workflowId)
            ?: return@withContext FireOutcome(WorkflowRunStatus.FAILED, "workflow_not_found", "")
        val ledgerId = agentRunRepo.open(
            kind = me.rerere.rikkahub.data.agentrun.AgentRunKind.Workflow,
            domainId = workflowId,
            metadata = buildJsonObject {
                put("name", loaded.entity.name)
                put("trigger", loaded.definition.trigger::class.simpleName ?: "unknown")
            },
        )
        persistAndReturn(
            workflowId, System.currentTimeMillis(), System.nanoTime(), WorkflowRunStatus.FAILED, reason, "", ledgerId,
        )
    }

    private suspend fun fireLocked(
        workflowId: String,
        manual: Boolean,
        trigger: kotlinx.serialization.json.JsonObject,
    ): FireOutcome {
        val firedAtMs = System.currentTimeMillis()
        val started = System.nanoTime()
        val loaded = repository.getById(workflowId)
            ?: return FireOutcome(WorkflowRunStatus.FAILED, "workflow_not_found", "")
        val def = loaded.definition
        val entity = loaded.entity

        // Phase 24 — the cross-pillar ledger row for this fire (a fresh row per fire, domain_id
        // = the workflow id), opened only by the path that ends the fire. Skips (disabled, pause,
        // quiet hours, daily caps, cooldown, conditions) pass null instead: a noisy trigger's
        // skips flooded the shared ledger and pushed other pillars' runs out. They are still
        // recorded in the workflow's history.
        suspend fun ledger(): String = agentRunRepo.open(
            kind = me.rerere.rikkahub.data.agentrun.AgentRunKind.Workflow,
            domainId = workflowId,
            metadata = buildJsonObject {
                put("name", entity.name)
                put("trigger", def.trigger::class.simpleName ?: "unknown")
            },
        )

        if (!entity.enabled) {
            return persistAndReturn(workflowId, firedAtMs, started, WorkflowRunStatus.SKIPPED_DISABLED, null, "", null)
        }

        // The global pause and the quiet window are honoured by cron but
        // were not honoured here, so "pause all automations" left every workflow running. Same
        // decision function, so the two surfaces cannot drift again.
        run {
            // The load-guarded raw flow, not the dummy-seeded placeholder
            // snapshot: the placeholder produced phantom decisions on cold start, and
            // BootRestoreGateCoverageTest pins every boot-capable file against reading it.
            val settings = settingsStore.settingsFlowRaw.first()
            pauseOrQuiet(settings, firedAtMs, manual)?.let { status ->
                return persistAndReturn(workflowId, firedAtMs, started, status, null, "", null)
            }
            // The global daily cap on background runs, shared with scheduled jobs. 0 = no cap.
            val cap = settings.headlessMaxRunsPerDay
            if (!manual && cap > 0) {
                val ranToday = runCatching {
                    me.rerere.rikkahub.service.headlessRunsSince(
                        cronRunRepo,
                        repository,
                        me.rerere.rikkahub.service.dailyCapStartMs(firedAtMs),
                    )
                }.onFailure { Log.w(TAG, "global daily cap count failed for $workflowId", it) }.getOrDefault(0)
                if (me.rerere.rikkahub.service.dailyCapReached(cap, ranToday)) {
                    return persistAndReturn(
                        workflowId, firedAtMs, started, WorkflowRunStatus.SKIPPED_DAILY_CAP,
                        "daily limit of $cap background runs reached", "", null,
                    )
                }
            }
        }

        // Trigger runtime pre-flight — surface "this trigger needs setup" as an explicit
        // FAILED row in history so the user sees WHY the workflow doesn't fire instead of
        // just "Never run". The audit found these were silently dying:
        //  - geofence triggers without ACCESS_FINE_LOCATION + ACCESS_BACKGROUND_LOCATION
        //  - notification_received without notification listener bound
        //  - app_launched / app_closed without accessibility service running
        triggerRuntimeCheck(def.trigger)?.let { reason ->
            return persistAndReturn(workflowId, firedAtMs, started, WorkflowRunStatus.FAILED, reason, "", ledger())
        }

        // Cooldown gate. NOTE: must use `lastActualFireAtMs` (most-recent SUCCESS/FAILED
        // from history) — NOT `entity.lastRunAtMs`, which gets overwritten on every
        // attempt INCLUDING skips. Using the projected column would let SKIPPED_COOLDOWN
        // fires push the cooldown window forward indefinitely; the cooldown could never
        // be satisfied by waiting.
        val lastActualFireMs = if (def.cooldownSeconds > 0) repository.lastActualFireAtMs(workflowId) else null
        if (CooldownGate.isWithinCooldown(def.cooldownSeconds, lastActualFireMs, firedAtMs)) {
            return persistAndReturn(workflowId, firedAtMs, started, WorkflowRunStatus.SKIPPED_COOLDOWN, null, "", null)
        }

        // Daily-cap gate. A page watcher without its own cap gets one: a noisy page checked
        // every 15 minutes otherwise used up the 100 background runs a day everything shares.
        val runsPerDay = runsPerDayCap(def)
        if (runsPerDay != null) {
            val today = LocalDate.now(ZoneId.systemDefault()).toString()
            val countedToday = if (entity.runsTodayDate == today) entity.runsTodayCount else 0
            if (countedToday >= runsPerDay) {
                return persistAndReturn(workflowId, firedAtMs, started, WorkflowRunStatus.SKIPPED_DAILY_CAP, null, "", null)
            }
        }

        // Conditions
        if (def.conditions.isNotEmpty()) {
            val ctx = contextProvider.snapshot(needsLocation = ConditionEvaluator.needsLocation(def.conditions))
            val cr = ConditionEvaluator.evaluateAll(def.conditions, ctx)
            if (cr is ConditionEvaluator.Result.FailedAt) {
                return persistAndReturn(
                    workflowId, firedAtMs, started, WorkflowRunStatus.SKIPPED_CONDITIONS,
                    "condition[${cr.index}] failed: ${cr.reason}", "", null,
                )
            }
        }

        val tools = toolsFor(def)
            ?: return persistAndReturn(workflowId, firedAtMs, started, WorkflowRunStatus.FAILED, "no_workflows_assistant", "", ledger())

        // Execute the action sequence. ActionRunner enforces per-action timeout + HARDLINE.
        // Persist a RUNNING row BEFORE the first action so a killed
        // process leaves a visible history row the boot sweep can close; hold a bounded
        // partial wake lock and enforce an overall run budget (in addition to per-action
        // timeouts, which a sequence of slow actions could otherwise outlive indefinitely).
        val runRowId = runCatching { repository.beginFire(workflowId, firedAtMs) }
            .onFailure { Log.w(TAG, "beginFire row write failed for $workflowId", it) }
            .getOrNull()
        val ledgerId = ledger()
        // Phase 3 - durable runs: a checkpoint after every step lets a run killed by the system
        // resume where it stopped (see WorkflowCheckpoints / resume).
        val checkpoint = runRowId?.let {
            RunCheckpoint(it, workflowId, firedAtMs, ledgerId, 0, runContext(trigger), epoch = me.rerere.rikkahub.service.LiveWork.epoch)
                .also { cp -> WorkflowCheckpoints.write(contextProvider.appContext, cp) }
        }
        return holdingForeground {
            execute(workflowId, entity.name, def, tools, firedAtMs, started, ledgerId, runRowId, checkpoint, trigger, resumed = false, manual = manual)
        }
    }

    /**
     * Runs [block] (a run's steps and the write that closes its history row) under the
     * foreground hold, so a run started by an event, at boot, from the home-screen shortcut or
     * by a resume is not cut off while the phone is idle. A time-schedule worker that is
     * already a foreground service ([PromotedWorkflowWorker]) runs without it. Best effort: a
     * refused hold is logged and the run goes on as before.
     */
    private suspend fun <T> holdingForeground(block: suspend () -> T): T {
        if (kotlinx.coroutines.currentCoroutineContext()[PromotedWorkflowWorker] != null) return block()
        val release = try {
            holdForeground()
        } catch (failure: Exception) {
            Log.w(TAG, "foreground hold refused; the run goes on without it", failure)
            null
        }
        try {
            return block()
        } finally {
            if (release != null) {
                try {
                    release()
                } catch (failure: Exception) {
                    Log.w(TAG, "foreground hold release failed", failure)
                }
            }
        }
    }

    /**
     * Runs [def]'s steps for a fire, or for a resume after a process loss: publishes the live
     * run (the Operate HUD, and the Stop button checked at every step boundary), holds a bounded
     * partial wake lock, keeps the checkpoint, applies the overall budget and closes the history
     * row. A resume used to skip all but the checkpoint and the row.
     */
    private suspend fun execute(
        workflowId: String,
        name: String,
        def: WorkflowDefinition,
        tools: List<Tool>,
        firedAtMs: Long,
        started: Long,
        ledgerId: String,
        runRowId: Long?,
        initial: RunCheckpoint?,
        trigger: kotlinx.serialization.json.JsonObject,
        resumed: Boolean,
        /** His own run (a resume is not): its run_workflow chain passes quiet hours too. */
        manual: Boolean = false,
    ): FireOutcome {
        val wakeLock = acquireWorkflowWakeLock()
        // A Stop that landed before this run began belongs to no run.
        abortRequested.remove(workflowId)
        val runStartedAtMs = System.currentTimeMillis()
        val actionTools = def.actions.map { it.tool }
        _activeRuns.update { runs ->
            runs + (workflowId to LiveRun(
                workflowId = workflowId,
                name = name,
                startedAtMs = runStartedAtMs,
                total = def.actions.size,
                currentIndex = (initial?.nextIndex ?: 0) - 1,
                status = "running",
                detail = null,
                tools = actionTools,
            ))
        }
        var lastIndex = -1
        val appContext = contextProvider.appContext
        var checkpoint = initial
        val extras = WorkflowActionRunner.Extras(
            trigger = trigger,
            modelCaller = modelCaller,
            runWorkflow = { target -> chainFire(workflowId, target, rootManual = manual) },
            startAt = initial?.nextIndex ?: 0,
            initialContext = initial?.context,
            checkpoint = { next, ctx ->
                checkpoint = checkpoint?.copy(nextIndex = next, context = ctx)?.also { WorkflowCheckpoints.write(appContext, it) }
            },
            beforeSideEffect = { idx ->
                checkpoint = checkpoint?.copy(sideEffectAt = idx)?.also { WorkflowCheckpoints.write(appContext, it) }
            },
        )
        // A replay that taps, types or opens apps gets the agent pill (its Pause and Stop) the
        // way a chat turn does; a run that only reads or messages works in the background.
        val drivesScreen = def.actions.any { bringsUpAgentPill(it.tool) } && AgentOverlay.canShow(appContext)
        if (drivesScreen) AgentOverlay.show(appContext)
        val budgeted = try {
            withTimeoutOrNull(WORKFLOW_MAX_RUN_MS) {
                actionRunner.run(def.actions, tools, recordedGrant = def.recordedGrant, extras = extras) { update ->
                    lastIndex = update.index
                    if (drivesScreen) {
                        AgentOverlay.update(agentOverlayStatus(name, update.tool, update.index, update.total))
                    }
                    _activeRuns.update { runs ->
                        val live = runs[workflowId] ?: return@update runs
                        runs + (workflowId to live.copy(currentIndex = update.index, detail = update.detail ?: live.detail))
                    }
                    !abortRequested.contains(workflowId)
                }
            }
        } catch (cancelled: CancellationException) {
            // A Stop (or a turn-budget timeout on a workflow_run
            // tool call, or app-scope shutdown) used to unwind straight past everything below:
            // the workflow_runs row stayed RUNNING until the next launch recovered it, the
            // ledger row stayed `running`, the HUD showed "running" for the rest of the
            // process, and the abort flag survived - so the NEXT fire aborted at its first
            // step boundary. Close all four under NonCancellable, then rethrow.
            withContext(NonCancellable) {
                abortRequested.remove(workflowId)
                _activeRuns.update { runs ->
                    val live = runs[workflowId] ?: return@update runs
                    runs + (workflowId to live.copy(
                        currentIndex = lastIndex,
                        status = "cancelled",
                        detail = "cancelled",
                    ))
                }
                persistAndReturn(
                    workflowId,
                    firedAtMs,
                    started,
                    WorkflowRunStatus.ABORTED,
                    "cancelled",
                    "",
                    ledgerId,
                    runRowId,
                )
            }
            throw cancelled
        } finally {
            if (drivesScreen) AgentOverlay.hide(appContext)
            runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
            // A finished, failed or stopped run never resumes.
            runRowId?.let { WorkflowCheckpoints.clear(appContext, it) }
        }
        abortRequested.remove(workflowId)
        val result = budgeted ?: WorkflowActionRunner.RunResult(
            success = false,
            error = "run_timeout: exceeded ${WORKFLOW_MAX_RUN_MS / 60_000}min overall budget",
            summary = "",
        )
        val status = when {
            result.error == WorkflowActionRunner.ABORTED_ERROR -> WorkflowRunStatus.ABORTED
            result.success -> WorkflowRunStatus.SUCCESS
            else -> WorkflowRunStatus.FAILED
        }
        val finalStatus = when (status) {
            WorkflowRunStatus.SUCCESS -> "success"
            WorkflowRunStatus.ABORTED -> "aborted"
            else -> "failed"
        }
        _activeRuns.update { runs ->
            val live = runs[workflowId] ?: return@update runs
            runs + (workflowId to live.copy(currentIndex = lastIndex, status = finalStatus, detail = result.error))
        }
        val error = result.error?.let { if (resumed) "resumed after a restart; $it" else it }
        return persistAndReturn(workflowId, firedAtMs, started, status, error, result.summary, ledgerId, runRowId)
    }

    /** P1.3.3 - bounded partial wake lock so a fire survives screen-off; released in finally. */
    /** The fast model (else the chat model) for model steps; the same one-shot call the forge judge makes. */
    private val modelCaller: suspend (String) -> String? by lazy {
        me.rerere.rikkahub.data.forge.SkillEvaluator.judgeWith(
            settingsStore,
            org.koin.java.KoinJavaComponent.getKoin().get<me.rerere.ai.provider.ProviderManager>(),
        )
    }

    /**
     * The workflows a chained fire came through, so a chain can neither loop nor grow long, and
     * whether its root was his own run ([manual]): only then do its links pass quiet hours.
     */
    private class WorkflowChain(val ids: List<String>, val manual: Boolean) :
        kotlin.coroutines.AbstractCoroutineContextElement(Key) {
        companion object Key : kotlin.coroutines.CoroutineContext.Key<WorkflowChain>
    }

    /**
     * A run_workflow step: fires [target] unless that would loop back or pass [MAX_CHAIN]. The
     * chain's root decides whether it is his run; [rootManual] is [current]'s own flag, used when
     * [current] is the root.
     */
    private suspend fun chainFire(current: String, target: String, rootManual: Boolean): FireOutcome {
        val outer = kotlinx.coroutines.currentCoroutineContext()[WorkflowChain]
        val chain = (outer?.ids ?: emptyList()) + current
        if (target in chain) return FireOutcome(WorkflowRunStatus.FAILED, "refused: it would loop back to $target", "")
        if (chain.size >= MAX_CHAIN) return FireOutcome(WorkflowRunStatus.FAILED, "refused: chains stop at $MAX_CHAIN workflows", "")
        val manual = outer?.manual ?: rootManual
        return withContext(WorkflowChain(chain, manual)) { fire(target, manual = manual, waitForLock = false) }
    }

    /**
     * The tool surface a workflow runs with (fire, dry run and resume alike): its authoring
     * assistant's; for a workflow older than that id, or whose assistant was deleted, the first
     * assistant with Workflows on, logged because the user's intent may differ. Null when no
     * assistant qualifies. Reads the load-guarded raw settings: on a cold start the placeholder
     * snapshot has no assistants and recorded a phantom failed run.
     */
    private suspend fun toolsFor(def: me.rerere.rikkahub.workflow.model.WorkflowDefinition): List<me.rerere.ai.core.Tool>? {
        toolSurface?.let { return it(def) }
        val settings = settingsStore.settingsFlowRaw.first()
        val storedId = def.authoringAssistantId
        val assistant = settings.assistants.firstOrNull { storedId != null && it.id.toString() == storedId }
            ?: settings.assistants.firstOrNull { asst ->
                asst.localTools.any { it is me.rerere.rikkahub.data.ai.tools.LocalToolOption.Workflows }
            }?.also {
                if (storedId != null) Log.w(TAG, "authoring assistant $storedId of workflow ${def.id} no longer exists; using ${it.id}")
            }
            ?: return null
        // Headless: the sub-agent recursion guard keeps a step from spawning a sub-agent that
        // fires another workflow_run, and so on.
        return localTools.getTools(
            assistant.localTools,
            me.rerere.rikkahub.data.ai.tools.ToolInvocationContext(
                callerAssistantId = assistant.id.toString(),
                callerConversationId = null,
                isHeadless = true,
            ),
        )
    }

    /**
     * Phase 3 - "what happens if this fires now?": every step runs with its data, except that
     * anything that would change something is reported instead of done. Nothing is recorded.
     */
    suspend fun dryRun(
        workflowId: String,
        trigger: kotlinx.serialization.json.JsonObject = kotlinx.serialization.json.JsonObject(emptyMap()),
    ): WorkflowActionRunner.RunResult = withContext(Dispatchers.IO) {
        val def = repository.getById(workflowId)?.definition
            ?: return@withContext WorkflowActionRunner.RunResult(false, "workflow_not_found", "")
        val tools = toolsFor(def)
            ?: return@withContext WorkflowActionRunner.RunResult(false, "no_workflows_assistant", "")
        withTimeoutOrNull(WORKFLOW_MAX_RUN_MS) {
            actionRunner.run(
                def.actions,
                tools,
                recordedGrant = def.recordedGrant,
                extras = WorkflowActionRunner.Extras(trigger = trigger, dryRun = true, modelCaller = modelCaller),
            )
        } ?: WorkflowActionRunner.RunResult(false, "run_timeout", "")
    }

    /**
     * Phase 3 - continues a run the system killed, from its last finished step, and closes its
     * history row. Called by the startup sweep for resumable checkpoints only.
     */
    suspend fun resume(checkpoint: RunCheckpoint): FireOutcome = withContext(Dispatchers.IO) {
        lockFor(checkpoint.workflowId).withLock {
            // Checked again under the lock: a run that was still live when the sweep looked has
            // finished (and closed its row) while this waited, and must not run its steps again.
            if (!repository.isRunning(checkpoint.runRowId)) {
                WorkflowCheckpoints.clear(contextProvider.appContext, checkpoint.runRowId)
                return@withLock FireOutcome(WorkflowRunStatus.SUCCESS, null, "already finished; not resumed")
            }
            val started = System.nanoTime()
            val loaded = repository.getById(checkpoint.workflowId)
            val def = loaded?.definition
            val tools = def?.let { toolsFor(it) }
            // The gates a fire checks still hold: a workflow disabled or paused since the crash
            // does not act on the next launch. Closed, not deferred.
            val notResumed = when {
                loaded == null || def == null || tools == null -> "could not resume"
                !loaded.entity.enabled -> "not resumed (disabled)"
                else -> {
                    val settings = settingsStore.settingsFlowRaw.first()
                    when (
                        me.rerere.rikkahub.service.automationSkipReason(
                            nowMs = System.currentTimeMillis(),
                            pausedUntilMs = settings.automationsPausedUntilMs,
                            quietStartHour = settings.automationQuietStartHour,
                            quietEndHour = settings.automationQuietEndHour,
                        )
                    ) {
                        me.rerere.rikkahub.service.AutomationSkip.PAUSED -> "not resumed (automations paused)"
                        me.rerere.rikkahub.service.AutomationSkip.QUIET -> "not resumed (quiet hours)"
                        null -> null
                    }
                }
            }
            if (notResumed != null || loaded == null || def == null || tools == null) {
                WorkflowCheckpoints.clear(contextProvider.appContext, checkpoint.runRowId)
                return@withLock persistAndReturn(
                    checkpoint.workflowId, checkpoint.firedAtMs, started, WorkflowRunStatus.FAILED,
                    "process_lost: ${notResumed ?: "could not resume"}", "", checkpoint.ledgerId, checkpoint.runRowId,
                )
            }
            val trigger = checkpoint.context["trigger"] as? kotlinx.serialization.json.JsonObject
                ?: kotlinx.serialization.json.JsonObject(emptyMap())
            holdingForeground {
                execute(
                    checkpoint.workflowId, loaded.entity.name, def, tools, checkpoint.firedAtMs, started,
                    checkpoint.ledgerId, checkpoint.runRowId, checkpoint, trigger, resumed = true,
                )
            }
        }
    }

    private fun acquireWorkflowWakeLock(): android.os.PowerManager.WakeLock? = runCatching {
        val ctx = contextProvider.appContext
        ctx.getSystemService(android.os.PowerManager::class.java)
            ?.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "rikkahub:workflow_run")
            ?.also { it.setReferenceCounted(false); it.acquire(WORKFLOW_MAX_RUN_MS + 30_000L) }
    }.onFailure { Log.w(TAG, "workflow wake lock acquisition failed", it) }.getOrNull()

    /**
     * Pre-flight check for trigger types that depend on runtime state (a permission, a
     * service binding, Play Services availability). Returns null if the trigger can fire,
     * or a stable error code otherwise — the engine then records the fire as FAILED with
     * that reason and the user sees a clear "missing setup" message in workflow_get history.
     */
    private fun triggerRuntimeCheck(trigger: me.rerere.rikkahub.workflow.model.TriggerSpec): String? {
        val ctx = (this as Any).let {
            // Static context lookup via Koin so we don't need to take it as a constructor arg
            // (engine is shared across cron / sub-agent surfaces; minimising its DI surface
            // is worth a tiny lookup cost on the rare-fire path).
            org.koin.java.KoinJavaComponent.getKoin().get<android.content.Context>()
        }
        return when (trigger) {
            is me.rerere.rikkahub.workflow.model.TriggerSpec.GeofenceEnter,
            is me.rerere.rikkahub.workflow.model.TriggerSpec.GeofenceExit -> {
                val fineGranted = androidx.core.content.ContextCompat.checkSelfPermission(
                    ctx, android.Manifest.permission.ACCESS_FINE_LOCATION
                ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                val bgGranted = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                    androidx.core.content.ContextCompat.checkSelfPermission(
                        ctx, android.Manifest.permission.ACCESS_BACKGROUND_LOCATION
                    ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                } else true
                when {
                    !fineGranted -> "geofence_unavailable: ACCESS_FINE_LOCATION not granted — open Settings → Apps → Axon Agent → Permissions → Location and pick Allow all the time"
                    !bgGranted -> "geofence_unavailable: ACCESS_BACKGROUND_LOCATION not granted — open Settings → Apps → Axon Agent → Permissions → Location and pick Allow all the time"
                    else -> null
                }
            }
            is me.rerere.rikkahub.workflow.model.TriggerSpec.NotificationReceived -> {
                if (!me.rerere.rikkahub.data.ai.tools.local.NotificationListenerHandle.isBound()) {
                    "notification_listener_not_enabled: enable the Axon Agent notification listener in Settings → Apps → Special access → Notification access"
                } else null
            }
            is me.rerere.rikkahub.workflow.model.TriggerSpec.AppLaunched,
            is me.rerere.rikkahub.workflow.model.TriggerSpec.AppClosed -> {
                if (!me.rerere.rikkahub.data.ai.tools.local.AccessibilityServiceHandle.isRunning()) {
                    "accessibility_not_enabled: enable the Axon Agent accessibility service in Settings → Accessibility (required for app_launched / app_closed triggers)"
                } else null
            }
            is me.rerere.rikkahub.workflow.model.TriggerSpec.BluetoothDeviceConnected,
            is me.rerere.rikkahub.workflow.model.TriggerSpec.BluetoothDeviceDisconnected -> {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                    val granted = androidx.core.content.ContextCompat.checkSelfPermission(
                        ctx, android.Manifest.permission.BLUETOOTH_CONNECT
                    ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                    if (!granted) "bluetooth_connect_not_granted: BLUETOOTH_CONNECT runtime permission not granted — required on Android 12+ to read paired-device addresses"
                    else null
                } else null
            }
            else -> null
        }
    }

    private suspend fun persistAndReturn(
        workflowId: String,
        firedAtMs: Long,
        startedNanos: Long,
        status: WorkflowRunStatus,
        error: String?,
        summary: String,
        ledgerId: String?,
        runRowId: Long? = null,
    ): FireOutcome {
        val durationMs = (System.nanoTime() - startedNanos) / 1_000_000L
        runCatching {
            // P1.3.3 - a real action run already inserted its RUNNING row; close it in place
            // instead of writing a second history row.
            if (runRowId != null) {
                repository.finishFire(
                    rowId = runRowId,
                    workflowId = workflowId,
                    firedAtMs = firedAtMs,
                    status = status,
                    durationMs = durationMs,
                    errorMessage = error,
                )
            } else {
                repository.recordFire(
                    workflowId = workflowId,
                    firedAtMs = firedAtMs,
                    status = status,
                    durationMs = durationMs,
                    errorMessage = error,
                )
            }
        }.onFailure { Log.w(TAG, "recordFire failed for $workflowId", it) }
        // A FAILED fire notifies (default on) so the user sees it without
        // watching the runs board. Best-effort: a notification problem never masks the fire.
        if (status == WorkflowRunStatus.FAILED) {
            runCatching {
                val settings = settingsStore.settingsFlowRaw.first()
                if (settings.workflowFailureNotify) {
                    val name = repository.getById(workflowId)?.definition?.name ?: workflowId
                    val ctx = contextProvider.appContext
                    val nm = ctx.getSystemService(android.app.NotificationManager::class.java)
                    if (nm.getNotificationChannel(WORKFLOW_FAILURE_CHANNEL) == null) {
                        nm.createNotificationChannel(
                            android.app.NotificationChannel(
                                WORKFLOW_FAILURE_CHANNEL,
                                "Workflow runs",
                                android.app.NotificationManager.IMPORTANCE_DEFAULT,
                            ),
                        )
                    }
                    val pending = android.app.PendingIntent.getActivity(
                        ctx,
                        WORKFLOW_FAILURE_REQUEST,
                        android.content.Intent(
                            ctx,
                            me.rerere.rikkahub.RouteActivity::class.java,
                        ).apply {
                            action = me.rerere.rikkahub.ACTION_OPEN_RUNS
                            flags = android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP or
                                android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP
                        },
                        android.app.PendingIntent.FLAG_UPDATE_CURRENT or
                            android.app.PendingIntent.FLAG_IMMUTABLE,
                    )
                    me.rerere.rikkahub.utils.NotificationUtil.notify(
                        ctx,
                        WORKFLOW_FAILURE_CHANNEL,
                        (workflowId.hashCode() and 0x3FFF) + 51_000,
                    ) {
                        title = ctx.getString(me.rerere.rikkahub.R.string.workflow_failure_notif_title)
                        content = ctx.getString(
                            me.rerere.rikkahub.R.string.workflow_failure_notif_body,
                            name,
                            error ?: "",
                        )
                        autoCancel = true
                        useDefaults = true
                        contentIntent = pending
                    }
                }
            }.onFailure { Log.w(TAG, "workflow failure notify skipped", it) }
        }
        // Phase 24 — mirror the terminal outcome into the cross-pillar ledger. Every
        // WorkflowRunStatus is terminal from the ledger's point of view: SUCCESS →
        // succeeded; FAILED → failed; every SKIPPED_* variant → cancelled (the fire was
        // accepted but a gate stopped it — not a failure, not a success). A noisy skip has no
        // ledger row (null); the workflow's own history above is its record.
        val ledgerStatus = when (status) {
            WorkflowRunStatus.SUCCESS -> me.rerere.rikkahub.data.agentrun.AgentRunStatus.succeeded
            WorkflowRunStatus.FAILED -> me.rerere.rikkahub.data.agentrun.AgentRunStatus.failed
            else -> me.rerere.rikkahub.data.agentrun.AgentRunStatus.cancelled
        }
        if (ledgerId != null) {
            agentRunRepo.markTerminal(
                id = ledgerId,
                status = ledgerStatus,
                lastError = error ?: if (ledgerStatus == me.rerere.rikkahub.data.agentrun.AgentRunStatus.cancelled) status.name else null,
            )
        }
        return FireOutcome(status, error, summary)
    }

    companion object {
        private const val TAG = "WorkflowEngine"

        // Workflow-failure notification channel + request code.
        private const val WORKFLOW_FAILURE_CHANNEL = "workflow_runs"
        private const val WORKFLOW_FAILURE_REQUEST = 410_700

        /**
         * Overall budget for one fire (all actions + retries). The
         * per-action timeout alone let a long sequence run far past the turn-level budget.
         */
        internal const val WORKFLOW_MAX_RUN_MS = 10L * 60_000L

        /** Runs a day for a page watcher that sets no cap of its own. */
        internal const val WEB_WATCH_RUNS_PER_DAY = 12
    }

    /** A run_workflow chain stops at this many workflows. */
    internal val MAX_CHAIN = 3

    data class FireOutcome(
        val status: WorkflowRunStatus,
        val error: String?,
        val summary: String,
    )
}

/**
 * Marks a fire that runs inside a time-schedule worker already promoted to a foreground
 * service: its own notice keeps the process alive, so the engine takes no second hold.
 */
internal class PromotedWorkflowWorker : kotlin.coroutines.AbstractCoroutineContextElement(Key) {
    companion object Key : kotlin.coroutines.CoroutineContext.Key<PromotedWorkflowWorker>
}

/**
 * Cooldown decision in isolation so the (load-bearing) gate logic can be unit-tested
 * without spinning up Room + the engine. The rule: use the most-recent SUCCESS/FAILED
 * fire time, not the workflow row's projected lastRunAtMs (the projected column is
 * bumped on every attempt — including skips — so it can't be the cooldown anchor).
 */
internal object CooldownGate {
    fun isWithinCooldown(cooldownSeconds: Int, lastActualFireMs: Long?, nowMs: Long): Boolean {
        if (cooldownSeconds <= 0) return false
        if (lastActualFireMs == null) return false
        return nowMs < lastActualFireMs + cooldownSeconds * 1000L
    }
}

/**
 * Sequential action runner — wraps [me.rerere.rikkahub.service.DirectModeActionRunner]'s
 * core logic but on the workflow side, since direct-mode's own runner takes a slightly
 * different action shape. Same HARDLINE-then-execute semantics.
 *
 * Per-action timeout is the action's [WorkflowAction.timeoutSeconds] field; default 60s.
 */
class WorkflowActionRunner {

    data class RunResult(
        val success: Boolean,
        val error: String?,
        val summary: String,
        /** Phase 3 - one line per step: what ran, what was skipped or stubbed, how long. */
        val steps: List<me.rerere.rikkahub.workflow.execution.StepRecord> = emptyList(),
        /** Phase 3 - the run's data at the end (trigger details and step outputs). */
        val context: kotlinx.serialization.json.JsonObject = me.rerere.rikkahub.workflow.execution.runContext(),
    )

    /** SOTA plan 5.1 - step boundary notifications for the Operate HUD. */
    enum class StepPhase { STARTED, SUCCEEDED, FAILED }

    data class StepUpdate(
        val index: Int,
        val total: Int,
        val tool: String,
        val phase: StepPhase,
        val detail: String? = null,
    )

    fun interface StepObserver {
        /** Return false to abort the run before the next step executes. */
        suspend fun onStep(update: StepUpdate): Boolean
    }

    /** Phase 3 - what a step needs beyond the tool registry. */
    class Extras(
        /** The trigger's details, readable as `{{trigger.*}}`. */
        val trigger: kotlinx.serialization.json.JsonObject = kotlinx.serialization.json.JsonObject(emptyMap()),
        /** Stub every step that would change something; read-only tools still run. */
        val dryRun: Boolean = false,
        /** F8 - this run's claim on the phone ([me.rerere.rikkahub.data.ai.tools.DeviceLock]). */
        val phoneKey: String = "workflow/" + kotlin.uuid.Uuid.random(),
        /** Answers a model step's prompt; null leaves model steps unavailable. */
        val modelCaller: (suspend (String) -> String?)? = null,
        /** Fires another workflow and returns how that fire ended. */
        val runWorkflow: (suspend (String) -> WorkflowEngine.FireOutcome)? = null,
        /** Resume point after a process loss: the first step to run and the data so far. */
        val startAt: Int = 0,
        val initialContext: kotlinx.serialization.json.JsonObject? = null,
        /** Called after each finished step with the next index and the data so far. */
        val checkpoint: (suspend (Int, kotlinx.serialization.json.JsonObject) -> Unit)? = null,
        /** Called just before a step that may change something runs, with its index. */
        val beforeSideEffect: (suspend (Int) -> Unit)? = null,
    )

    private sealed interface StepOutcome {
        data class Ok(val output: kotlinx.serialization.json.JsonObject, val status: String = "ok") : StepOutcome
        data class Fail(val error: String, val detail: String?) : StepOutcome
    }

    suspend fun run(
        actions: List<WorkflowAction>,
        availableTools: List<Tool>,
        /**
         * Create-time approval for a recorded workflow. Null keeps the old
         * behaviour: every unattended-forbidden tool is refused. Declared before [observer] so the
         * existing trailing-lambda call site keeps working.
         */
        recordedGrant: me.rerere.rikkahub.workflow.model.RecordedGrant? = null,
        extras: Extras = Extras(),
        observer: StepObserver? = null,
    ): RunResult {
        val outputs = mutableListOf<String>()
        val records = mutableListOf<me.rerere.rikkahub.workflow.execution.StepRecord>()
        var context = extras.initialContext ?: me.rerere.rikkahub.workflow.execution.runContext(extras.trigger)
        // Bound once per fire: the grant only covers the exact action list the user approved.
        val grantActionsHash = me.rerere.rikkahub.workflow.model.recordedActionsHash(actions)
        fun done(success: Boolean, error: String?): RunResult {
            // The run is over: an agent waiting for the phone need not wait out the lease.
            me.rerere.rikkahub.data.ai.tools.DeviceLock.release(extras.phoneKey)
            return RunResult(
                success, error, outputs.joinToString("\n").let { if (success) it.take(2000) else it }, records.toList(), context,
            )
        }
        for ((idx, action) in actions.withIndex()) {
            if (idx < extras.startAt) continue
            val started = System.currentTimeMillis()
            // SOTA plan 5.1 - step boundary for the Operate HUD; false = cooperative abort.
            val proceed = observer?.onStep(
                StepUpdate(index = idx, total = actions.size, tool = action.tool, phase = StepPhase.STARTED),
            ) ?: true
            if (!proceed) return done(false, ABORTED_ERROR)

            // Phase 3 - `when`: a step whose condition is false is skipped, not failed.
            val condition = action.condition
            if (condition != null && !me.rerere.rikkahub.workflow.execution.evaluateCondition(condition, context)) {
                outputs += "[$idx] ${action.tool}: skipped"
                records += me.rerere.rikkahub.workflow.execution.StepRecord(idx, action.tool, action.id, "skipped", condition)
                observer?.onStep(StepUpdate(idx, actions.size, action.tool, StepPhase.SUCCEEDED, "skipped"))
                extras.checkpoint?.invoke(idx + 1, context)
                continue
            }

            // Phase 3 - `for_each`: the step runs once per element, which it sees as {{item}}.
            val items: List<kotlinx.serialization.json.JsonElement?> = when (val source = action.forEach) {
                null -> listOf(null)
                else -> {
                    val resolved = me.rerere.rikkahub.workflow.execution.fillTemplates(
                        kotlinx.serialization.json.JsonPrimitive(source), context,
                    )
                    val list = (resolved as? kotlinx.serialization.json.JsonArray)
                        ?: ((resolved as? kotlinx.serialization.json.JsonObject)?.get("items") as? kotlinx.serialization.json.JsonArray)
                    if (list == null) {
                        observer?.onStep(StepUpdate(idx, actions.size, action.tool, StepPhase.FAILED, "for_each_not_a_list"))
                        records += me.rerere.rikkahub.workflow.execution.StepRecord(idx, action.tool, action.id, "failed", "for_each is not a list")
                        return done(false, "action $idx: for_each '$source' is not a list")
                    }
                    list.take(MAX_FOR_EACH)
                }
            }

            val results = mutableListOf<kotlinx.serialization.json.JsonObject>()
            var stepStatus = "ok"
            for (item in items) {
                val stepContext = if (item == null) context else kotlinx.serialization.json.JsonObject(context + ("item" to item))
                val args = me.rerere.rikkahub.workflow.execution.fillStepArgs(action.tool, action.args, stepContext)
                when (val outcome = executeStep(idx, actions.size, action, args, availableTools, recordedGrant, grantActionsHash, extras, observer)) {
                    is StepOutcome.Ok -> {
                        results += outcome.output
                        if (outcome.status != "ok") stepStatus = outcome.status
                    }
                    is StepOutcome.Fail -> {
                        if (action.onError == "continue") {
                            outputs += "[$idx] ${action.tool}: ${outcome.error} — continued"
                            results += kotlinx.serialization.json.buildJsonObject {
                                put("error", kotlinx.serialization.json.JsonPrimitive(outcome.error))
                            }
                            stepStatus = "continued"
                        } else {
                            records += me.rerere.rikkahub.workflow.execution.StepRecord(
                                idx, action.tool, action.id, "failed", outcome.error.take(300), System.currentTimeMillis() - started,
                            )
                            return done(false, outcome.error)
                        }
                    }
                }
            }
            val output = if (action.forEach == null) results.first() else kotlinx.serialization.json.buildJsonObject {
                put("results", kotlinx.serialization.json.JsonArray(results))
            }
            action.id?.let { context = me.rerere.rikkahub.workflow.execution.withStepOutput(context, it, output) }
            val preview = output["text"]?.let { me.rerere.rikkahub.workflow.execution.asText(it) } ?: output.toString()
            if (stepStatus != "continued") outputs += "[$idx] ${action.tool}: ${preview.take(200)}"
            records += me.rerere.rikkahub.workflow.execution.StepRecord(
                idx, action.tool, action.id, stepStatus, preview.take(300), System.currentTimeMillis() - started,
            )
            observer?.onStep(StepUpdate(idx, actions.size, action.tool, StepPhase.SUCCEEDED))
            extras.checkpoint?.invoke(idx + 1, context)
        }
        return done(true, null)
    }

    /** One execution of one step with its arguments already filled in. */
    private suspend fun executeStep(
        idx: Int,
        total: Int,
        action: WorkflowAction,
        args: kotlinx.serialization.json.JsonObject,
        availableTools: List<Tool>,
        recordedGrant: me.rerere.rikkahub.workflow.model.RecordedGrant?,
        grantActionsHash: String,
        extras: Extras,
        observer: StepObserver?,
    ): StepOutcome {
        fun text(value: String) = kotlinx.serialization.json.buildJsonObject {
            put("text", kotlinx.serialization.json.JsonPrimitive(value))
        }
        // The `wait` primitive: a scheduling pause, not a registry
        // tool (no approval/hardline involvement). Seconds clamp to 0.5..600.
        if (action.tool == me.rerere.rikkahub.workflow.model.WAIT_ACTION_TOOL) {
            val seconds = (args["seconds"]?.jsonPrimitive?.contentOrNull?.toFloatOrNull() ?: 1f).coerceIn(0.5f, 600f)
            if (!extras.dryRun) kotlinx.coroutines.delay((seconds * 1000f).toLong())
            return StepOutcome.Ok(text("wait: ${seconds}s"), if (extras.dryRun) "stubbed" else "ok")
        }
        // Phase 3 - a model step: the prompt (variables filled) goes to the model; a JSON
        // object in the answer becomes the step's data.
        if (action.tool == me.rerere.rikkahub.workflow.execution.MODEL_STEP_TOOL) {
            val prompt = args["prompt"]?.let { me.rerere.rikkahub.workflow.execution.asText(it) }.orEmpty()
            if (prompt.isBlank()) return StepOutcome.Fail("action $idx: model step needs a prompt", "bad_args")
            val caller = extras.modelCaller ?: return StepOutcome.Fail("action $idx: no model available for a model step", "no_model")
            val answer = withTimeoutOrNull(action.timeoutSeconds * 1000L) { caller(prompt) }
                ?: return StepOutcome.Fail("action $idx: the model gave no answer", "no_answer")
            return StepOutcome.Ok(me.rerere.rikkahub.workflow.execution.modelOutput(answer))
        }
        // Phase 3 - run another workflow (cycles and depth are refused by the engine).
        if (action.tool == me.rerere.rikkahub.workflow.execution.RUN_WORKFLOW_STEP_TOOL) {
            val target = args["workflow_id"]?.let { me.rerere.rikkahub.workflow.execution.asText(it) }.orEmpty()
            if (target.isBlank()) return StepOutcome.Fail("action $idx: run_workflow needs a workflow_id", "bad_args")
            if (extras.dryRun) return StepOutcome.Ok(text("would run workflow $target"), "stubbed")
            val runner = extras.runWorkflow ?: return StepOutcome.Fail("action $idx: run_workflow is not available here", "unavailable")
            // The child acts, so the step is marked first: a resume after a crash during the child
            // must not run it again.
            extras.beforeSideEffect?.invoke(idx)
            val chained = runner(target)
            if (chained.status == WorkflowRunStatus.SUCCESS) return StepOutcome.Ok(text("ran workflow $target"))
            // The pause, quiet hours or a run limit held the link back: the step is done, not failed.
            if (chained.status in CHAIN_HELD) return StepOutcome.Ok(text("${chainNotRunWords(chained.status)}; workflow $target did not run"))
            return StepOutcome.Fail("action $idx: workflow $target: ${chained.error ?: chainNotRunWords(chained.status)}", "chained_failed")
        }
        val argsJson = args.toString()
        val hardlineReason = HardlineCommandGuard.checkTool(action.tool, argsJson)
        if (hardlineReason != null) {
            logSafe("workflow hardline-blocked action $idx tool=${action.tool}: $hardlineReason")
            observer?.onStep(StepUpdate(idx, total, action.tool, StepPhase.FAILED, "hardline:$hardlineReason"))
            return StepOutcome.Fail("action $idx: hardline:$hardlineReason", "hardline")
        }
        // Ordered refusal:
        //  - a never-classified, unregistered name is a plain missing tool;
        //  - a classified tool the unattended policy refuses is refused regardless of
        //    whether it happens to be enabled right now;
        //  - a registered but unclassified tool fails closed.
        val tool = availableTools.find { it.name == action.tool }
        // A recorded workflow may run the tools its user approved when
        // saving it, but only while the grant still matches this exact action list.
        val unattendedAllowed = me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults
            .allowedInWorkflowAction(action.tool, recordedGrant, grantActionsHash)
        val policy = me.rerere.rikkahub.data.ai.tools.TOOL_POLICY_CLASSES[action.tool]
        if (tool == null && policy == null) {
            observer?.onStep(StepUpdate(idx, total, action.tool, StepPhase.FAILED, "unknown_tool"))
            return StepOutcome.Fail("action $idx: unknown_tool:${action.tool}", "unknown_tool")
        }
        // Unattended-forbidden tools can never run in a workflow: the create-time
        // approval covers the workflow, not each invocation. That is NO_ALWAYS_ALLOW
        // (per-call confirmation surfaces) plus UNATTENDED_FORBIDDEN (shell/remote
        // execution, automation authoring, device control, secrets). Same refusal
        // shape as the hardline check above.
        if (!unattendedAllowed) {
            val reason = if (action.tool in me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults.NO_ALWAYS_ALLOW) {
                "per_call_consent_required"
            } else {
                "unattended_forbidden"
            }
            logSafe("workflow blocked $reason action $idx tool=${action.tool}")
            observer?.onStep(StepUpdate(idx, total, action.tool, StepPhase.FAILED, reason))
            return StepOutcome.Fail(
                "action $idx: $reason:${action.tool} — this tool cannot run in an unattended workflow; it needs a live approval channel",
                reason,
            )
        }
        val resolvedTool = tool ?: run {
            observer?.onStep(StepUpdate(idx, total, action.tool, StepPhase.FAILED, "unknown_tool"))
            return StepOutcome.Fail("action $idx: unknown_tool:${action.tool}", "unknown_tool")
        }
        // F8 - a recorded tap on Send / Pay / Delete / Accept / Allow is never replayed with
        // nobody watching: the save-time approval covered the workflow, not that commitment.
        if (!extras.dryRun) {
            me.rerere.rikkahub.data.ai.tools.local.probeSensitiveTarget(action.tool, args)?.let { target ->
                logSafe("workflow blocked sensitive_target action $idx tool=${action.tool} kind=${target.kind.wire}")
                observer?.onStep(StepUpdate(idx, total, action.tool, StepPhase.FAILED, "sensitive_target"))
                return StepOutcome.Fail(
                    "action $idx: sensitive_target:${action.tool} would press \"${target.label}\", which " +
                        "${target.kind.wire}s something; an unattended workflow never does that. Run that step yourself.",
                    "sensitive_target",
                )
            }
        }
        // Phase 3 - a dry run executes only what reads; anything that changes the world is
        // reported with the arguments it would have received.
        val readsOnly = policy in me.rerere.rikkahub.data.ai.tools.AUTO_APPROVED_POLICY_CLASSES
        // A read that asks in a chat (read_file, calendar_query) is stubbed too: a dry run is
        // started by the model with arguments it chose, and ran such reads for real, unasked.
        val asksInChat = me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults.requiresApproval(action.tool)
        if (extras.dryRun && (!readsOnly || asksInChat)) {
            return StepOutcome.Ok(
                kotlinx.serialization.json.buildJsonObject {
                    put("dry_run", kotlinx.serialization.json.JsonPrimitive(true))
                    put("would_call", kotlinx.serialization.json.JsonPrimitive(action.tool))
                    put("args", args)
                    put("text", kotlinx.serialization.json.JsonPrimitive("would call ${action.tool} with $argsJson".take(400)))
                },
                "stubbed",
            )
        }
        // F8 - a replay drives the screen like an agent does: it takes the phone first, so it never
        // taps through a chat agent's work (the lock used to be the chat loop's alone).
        if (!extras.dryRun && action.tool in me.rerere.rikkahub.data.ai.tools.DeviceLock.SCREEN_TOOLS) {
            me.rerere.rikkahub.data.ai.tools.DeviceLock.take(
                me.rerere.rikkahub.data.ai.tools.DeviceLock.Holder(extras.phoneKey, "a workflow"),
            )?.let { busy ->
                observer?.onStep(StepUpdate(idx, total, action.tool, StepPhase.FAILED, "phone_busy"))
                return StepOutcome.Fail("action $idx: phone_busy: ${busy.label} is using the phone", "phone_busy")
            }
        }
        // Phase 3 - durability: mark the side effect before it can happen, so a resume after a
        // process loss never repeats a step that may already have sent or written something.
        if (!readsOnly) extras.beforeSideEffect?.invoke(idx)
        // Per-action resilience: every attempt runs under its own
        // timeout; [retry] re-runs transient failures; onError="continue" keeps the run
        // alive after the last attempt.
        var out: List<me.rerere.ai.ui.UIMessagePart>? = null
        var lastError: String? = null
        val attempts = action.retry.coerceIn(0, 3) + 1
        for (attempt in 0 until attempts) {
            lastError = null
            try {
                val result = withTimeoutOrNull(action.timeoutSeconds * 1000L) { resolvedTool.execute(args) }
                if (result == null) {
                    lastError = "timeout"
                    // A timeout does not stop the call: a step that may have acted could already
                    // have sent or written, and another attempt would do it twice.
                    if (!readsOnly) break
                    continue
                }
                // Most tools report a failure as an {"error": ...} answer rather than a throw;
                // it is a failed attempt, so retry and on_error apply.
                val toolError = me.rerere.rikkahub.data.ai.toolErrorMessage(result)
                if (toolError == null) {
                    out = result
                    break
                }
                logSafe("workflow action $idx tool=${action.tool} answered an error")
                lastError = "tool_error: $toolError".take(500)
            } catch (c: kotlinx.coroutines.CancellationException) {
                // Don't swallow cancellation — re-throw so structured concurrency can
                // unwind the fire (e.g. the engine scope is cancelled on shutdown).
                throw c
            } catch (t: Throwable) {
                logSafe("workflow action $idx tool=${action.tool} threw: ${t.message}")
                lastError = "${t::class.simpleName}: ${t.message.orEmpty()}".take(500)
            }
        }
        // P3 - a saved tap whose element is gone (renamed, moved) gets one re-find by the model in
        // the same app; the step is reported as repaired so the owner sees it changed.
        if (out == null && action.tool == CLICK_NODE_TOOL && lastError?.contains("no_match") == true && !extras.dryRun) {
            refindAndClick(idx, total, args, availableTools, extras, observer)?.let { return it }
        }
        if (out == null) {
            val isTimeout = lastError == "timeout"
            observer?.onStep(
                StepUpdate(idx, total, action.tool, StepPhase.FAILED, if (isTimeout) "timeout" else lastError?.substringBefore(':')),
            )
            return StepOutcome.Fail(
                if (isTimeout) "action $idx: ${action.tool} exceeded ${action.timeoutSeconds}s" else "action $idx: ${lastError.orEmpty()}",
                lastError,
            )
        }
        val textOut = out.filterIsInstance<me.rerere.ai.ui.UIMessagePart.Text>().joinToString("\n") { it.text }
        return StepOutcome.Ok(me.rerere.rikkahub.workflow.execution.stepOutput(textOut))
    }

    /**
     * P3 - one re-find for a saved tap that found nothing: the model is shown the step as recorded
     * and the clickable elements on screen now, and names one or none. The pick is checked like any
     * other tap (never a Send / Pay / Delete / Accept / Allow) before it is clicked. Null when there
     * is no model, no answer, or the click failed too: the step then fails as before.
     */
    private suspend fun refindAndClick(
        idx: Int,
        total: Int,
        args: kotlinx.serialization.json.JsonObject,
        availableTools: List<Tool>,
        extras: Extras,
        observer: StepObserver?,
    ): StepOutcome? {
        val caller = extras.modelCaller ?: return null
        val treeTool = availableTools.find { it.name == READ_TREE_TOOL } ?: return null
        val clickTool = availableTools.find { it.name == CLICK_NODE_TOOL } ?: return null
        val asJson = kotlinx.serialization.json.buildJsonObject { put("format", kotlinx.serialization.json.JsonPrimitive("json")) }
        val tree = cancellableCatching { treeTool.execute(asJson) }
            .onFailure { logSafe("workflow re-find: tree read failed: ${it.message}") }
            .getOrNull()
            ?.filterIsInstance<me.rerere.ai.ui.UIMessagePart.Text>()?.joinToString("") { it.text }
            ?: return null
        val nodes = refindCandidates(tree)
        if (nodes.isEmpty()) return null
        val by = args["by"]?.jsonPrimitive?.contentOrNull
        val value = args["value"]?.jsonPrimitive?.contentOrNull
        val locator = me.rerere.rikkahub.data.ai.tools.local.locatorOf(args["locator"] as? kotlinx.serialization.json.JsonObject)
        val prompt = me.rerere.rikkahub.data.ai.tools.local.refindPrompt(locator, by, value, nodes)
        val answer = withTimeoutOrNull(REFIND_TIMEOUT_MS) { caller(prompt) }
        val nodeId = me.rerere.rikkahub.data.ai.tools.local.refindAnswer(answer, nodes.mapTo(HashSet()) { it.first }) ?: return null
        val repaired = kotlinx.serialization.json.buildJsonObject { put("node_id", kotlinx.serialization.json.JsonPrimitive(nodeId)) }
        me.rerere.rikkahub.data.ai.tools.local.probeSensitiveTarget(CLICK_NODE_TOOL, repaired)?.let { target ->
            observer?.onStep(StepUpdate(idx, total, CLICK_NODE_TOOL, StepPhase.FAILED, "sensitive_target"))
            return StepOutcome.Fail("action $idx: the saved element is gone and the closest one, \"${target.label}\", would ${target.kind.wire} something", "sensitive_target")
        }
        val result = withTimeoutOrNull(REFIND_TIMEOUT_MS) {
            cancellableCatching { clickTool.execute(repaired) }.onFailure { logSafe("workflow re-find: click failed: ${it.message}") }.getOrNull()
        } ?: return null
        if (me.rerere.rikkahub.data.ai.toolErrorMessage(result) != null) return null
        val label = nodes.first { it.first == nodeId }.second
        logSafe("workflow action $idx repaired: \"${value.orEmpty().take(40)}\" -> \"${label.take(40)}\"")
        val text = "repaired: the saved element \"${value.orEmpty()}\" was not on screen; tapped \"$label\" instead. " +
            "Check the result, and record the workflow again if the app changed for good."
        return StepOutcome.Ok(
            kotlinx.serialization.json.JsonObject(
                me.rerere.rikkahub.workflow.execution.stepOutput(text) + ("repaired_to" to kotlinx.serialization.json.JsonPrimitive(label)),
            ),
            REPAIRED_STATUS,
        )
    }

    /**
     * Wrap [Log.w] in a guard so JVM unit tests (where android.util.Log is unmocked)
     * don't crash before the runner can return its actual result.
     */
    private fun logSafe(msg: String) {
        runCatching { Log.w(TAG, msg) }
    }

    companion object {
        const val ABORTED_ERROR = "aborted_by_user"
        private const val TAG = "WorkflowActionRunner"
        /** A for-each step runs on at most this many elements. */
        const val MAX_FOR_EACH = 20
        /** P3 - a step that found its element only after a re-find. */
        const val REPAIRED_STATUS = "repaired"
        private const val CLICK_NODE_TOOL = "click_node"
        private const val READ_TREE_TOOL = "read_window_tree"
        private const val REFIND_TIMEOUT_MS = 30_000L

        /** A chained fire these hold back is a finished run_workflow step with a note, not a failure. */
        private val CHAIN_HELD = setOf(
            WorkflowRunStatus.SKIPPED_QUIET,
            WorkflowRunStatus.SKIPPED_PAUSED,
            WorkflowRunStatus.SKIPPED_DAILY_CAP,
        )

        /** Plain words for a chained fire that did not run; a raw status name never reaches him. */
        private fun chainNotRunWords(status: WorkflowRunStatus): String = when (status) {
            WorkflowRunStatus.SKIPPED_QUIET -> "held: quiet hours"
            WorkflowRunStatus.SKIPPED_PAUSED -> "held: automations are paused"
            WorkflowRunStatus.SKIPPED_DAILY_CAP -> "held: today's run limit is reached"
            WorkflowRunStatus.SKIPPED_DISABLED -> "not run: it is turned off"
            WorkflowRunStatus.SKIPPED_COOLDOWN -> "not run: it is still in its cooldown"
            WorkflowRunStatus.SKIPPED_CONDITIONS -> "not run: its conditions were not met"
            else -> "it did not finish"
        }
    }
}

/**
 * P3 - the clickable or labelled elements of a read_window_tree answer as (node_id, label), at most
 * [me.rerere.rikkahub.data.ai.tools.local.REFIND_MAX_NODES]; empty when the answer is not a tree.
 */
internal fun refindCandidates(treeJson: String): List<Pair<String, String>> {
    val root = runCatching { kotlinx.serialization.json.Json.parseToJsonElement(treeJson) as? kotlinx.serialization.json.JsonObject }
        .onFailure { me.rerere.common.android.Logging.log("WorkflowEngine", "re-find: tree answer unreadable: ${it.message}") }
        .getOrNull() ?: return emptyList()
    val nodes = root["nodes"] as? kotlinx.serialization.json.JsonArray ?: return emptyList()
    return nodes.mapNotNull { element ->
        val node = element as? kotlinx.serialization.json.JsonObject ?: return@mapNotNull null
        fun str(key: String) = (node[key] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        val id = str("node_id") ?: return@mapNotNull null
        val label = str("text") ?: str("content_description") ?: str("view_id") ?: return@mapNotNull null
        val clickable = (node["clickable"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull == "true"
        id to (label + (str("class")?.substringAfterLast('.')?.let { " ($it)" } ?: "") + if (clickable) "" else " [not clickable]")
    }.take(me.rerere.rikkahub.data.ai.tools.local.REFIND_MAX_NODES)
}
