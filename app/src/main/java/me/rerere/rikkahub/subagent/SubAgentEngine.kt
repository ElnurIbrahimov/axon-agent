package me.rerere.rikkahub.subagent

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.core.MessageRole
import me.rerere.rikkahub.data.ai.STOP_REASON_CANCELLED
import me.rerere.rikkahub.data.ai.isCancelledTurn
import me.rerere.rikkahub.data.ai.limits.TurnBudget
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.agentrun.AgentRunKind
import me.rerere.rikkahub.data.agentrun.AgentRunRepository
import me.rerere.rikkahub.data.agentrun.AgentRunStatus
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.utils.cancellableCatching
import kotlin.uuid.Uuid

private const val TAG = "SubAgentEngine"

/** How long a background result waits for the parent's turn in flight before it is posted anyway. */
private const val PARENT_IDLE_WAIT_MS = 5 * 60_000L

/** With wait "any": how long the stopped members get to land their CANCELLED status. */
private const val STOP_REST_WAIT_MS = 10_000L

/** A dispatch to an agent he set to "only when I name it", without his naming it. */
private const val MENTION_ONLY_ERROR = "owner_names_only"

/** subagent_dispatch's task_id outside a crew chat with a board. */
private const val NO_BOARD_ERROR = "not_a_crew_chat"

/** A board claim for a helper outlasts the longest run (an expired lease drops the run id, and its result is refused). */
private const val BOARD_LEASE_MS = SubAgentDefaults.MAX_TIMEOUT_SECONDS * 1000L + 120_000L

/**
 * How long a foreground team waits for its join: a minute inside the dispatch's tool envelope,
 * so the members still working are stopped and the finished ones' results come back instead of
 * the envelope cancelling the whole call.
 */
internal val TEAM_FOREGROUND_WAIT_MS = me.rerere.rikkahub.data.ai.TOOL_ENVELOPE_OVERRIDE_MS.getValue("subagent_dispatch") - 60_000L

/**
 * The join wait for a team whose call's envelope ends at [envelopeEndsAtElapsedMs] (on the
 * [android.os.SystemClock.elapsedRealtime] clock, like [nowMs]): until a minute before
 * it (a turn budget above 15 minutes makes the envelope longer), else [TEAM_FOREGROUND_WAIT_MS].
 */
internal fun teamForegroundWaitMs(envelopeEndsAtElapsedMs: Long?, nowMs: Long): Long =
    envelopeEndsAtElapsedMs?.let { (it - nowMs - 60_000L).coerceAtLeast(0L) } ?: TEAM_FOREGROUND_WAIT_MS

/**
 * Turn a wait-for-completion outcome into a stop decision, stopping the still-running
 * generation via [stop] when the wait timed out. Returns true on timeout, false on
 * natural completion. The generation itself is NOT cancelled by withTimeoutOrNull — that
 * only abandons the wait, leaving the LLM call running in ChatService's own session job.
 * Left uncalled, a timed-out sub-agent keeps burning tokens (and, if it later succeeds,
 * races a duplicate parallel run against whatever the parent does next). [stop] is
 * responsible for its own failure handling (see the runCatching wrapper around
 * chatService.stopGeneration at the call site in [SubAgentEngine.executeRun]) — kept out
 * of this pure function so it stays testable without touching android.util.Log, which
 * isn't mocked in this module's plain-JVM unit tests. Split out the same way
 * CronJobWorker.finishRunLlm is, so a JVM test can pin the stop-on-timeout contract
 * without a live ChatService.
 */
/**
 * Full-protocol round - the cancellation twin of [finishSubAgentWait]: a cancelled (or
 * failed) run must also stop the child conversation's generation. Runs under
 * [NonCancellable] because the caller is inside a cancelled coroutine. Extracted so the
 * contract is pinned without a live ChatService, like [finishSubAgentWait].
 */
internal suspend fun stopChildGenerationOnCancel(stop: suspend () -> Unit) {
    withContext(NonCancellable) {
        runCatching { stop() }
            .onFailure { Log.w("SubAgentEngine", "cancel-time child stop failed", it) }
    }
}

/**
 * Whether a finished run posts its result into the chat that started it: a background run on its
 * own (a team posts once, from its join). A run Stop cancelled posts nothing: its report would
 * start a new turn about work he just stopped.
 */
internal fun shouldNotifyParent(run: SubAgentRun): Boolean =
    run.runInBackground && run.teamId == null && run.status != SubAgentStatus.CANCELLED

/** A background team's join posts unless Stop cancelled every member. */
internal fun shouldPostTeamJoin(runs: List<SubAgentRun>): Boolean =
    runs.any { it.status != SubAgentStatus.CANCELLED }

internal suspend fun finishSubAgentWait(completed: Boolean, stop: suspend () -> Unit): Boolean {
    if (!completed) {
        stop()
        return true
    }
    return false
}

/**
 * Resolves subagent_dispatch's `model_id` (uuid, provider model id, or display name) against
 * the CHAT-type models of ENABLED providers. #28: `model_id` was parsed, stored and
 * echoed back but never used to pick a model - the sub-agent silently inherited the parent's.
 * That silent fallback is the bug; this resolver fails loudly instead.
 */
internal object SubAgentModelResolver {
    sealed class Result {
        data object Inherit : Result()
        data class Resolved(val modelId: Uuid) : Result()
        data class Failed(val message: String) : Result()
    }

    /**
     * [modelIdInput] null/blank -> [Result.Inherit] (today's behavior unchanged). Otherwise
     * tried in order - uuid exact match, then case-insensitive exact match on [Model.modelId],
     * then case-insensitive exact match on [Model.displayName] - stopping at the first step
     * with any match. Exactly one match at a step resolves; more than one is ambiguous;
     * falling through all three with nothing is unknown. Both failure cases list the
     * candidates as "displayName (providerName) -> uuid" so the caller can retry unambiguously.
     */
    fun resolve(modelIdInput: String?, providers: List<ProviderSetting>): Result {
        if (modelIdInput.isNullOrBlank()) return Result.Inherit

        val chatModels: List<Pair<ProviderSetting, Model>> = providers
            .filter { it.enabled }
            .flatMap { provider -> provider.models.filter { it.type == ModelType.CHAT }.map { provider to it } }

        val asUuid = runCatching { Uuid.parse(modelIdInput) }.onFailure { me.rerere.rikkahub.data.ai.tools.logReadbackFailure(it) }.getOrNull()
        if (asUuid != null) {
            chatModels.firstOrNull { (_, model) -> model.id == asUuid }
                ?.let { (_, model) -> return Result.Resolved(model.id) }
        }

        val byModelId = chatModels.filter { (_, model) -> model.modelId.equals(modelIdInput, ignoreCase = true) }
        if (byModelId.size == 1) return Result.Resolved(byModelId[0].second.id)
        if (byModelId.size > 1) return Result.Failed(ambiguousMessage(modelIdInput, byModelId))

        val byDisplayName = chatModels.filter { (_, model) -> model.displayName.equals(modelIdInput, ignoreCase = true) }
        if (byDisplayName.size == 1) return Result.Resolved(byDisplayName[0].second.id)
        if (byDisplayName.size > 1) return Result.Failed(ambiguousMessage(modelIdInput, byDisplayName))

        return Result.Failed(unknownMessage(modelIdInput, chatModels))
    }

    private fun candidateLine(candidate: Pair<ProviderSetting, Model>): String {
        val (provider, model) = candidate
        return "${model.displayName} (${provider.name}) -> ${model.id}"
    }

    private fun ambiguousMessage(input: String, matches: List<Pair<ProviderSetting, Model>>): String =
        "model_id \"$input\" matches multiple models - retry with one of these uuids:\n" +
            matches.joinToString("\n") { candidateLine(it) }

    private fun unknownMessage(input: String, available: List<Pair<ProviderSetting, Model>>): String =
        if (available.isEmpty()) {
            "model_id \"$input\" did not match any model, and no chat models are available from enabled providers"
        } else {
            "model_id \"$input\" did not match any model. Available models:\n" +
                available.joinToString("\n") { candidateLine(it) }
        }
}

/**
 * #36: resolves subagent_dispatch's `agent` (a [SubAgentProfile] name) against the
 * user's configured profiles. Mirrors [SubAgentModelResolver]'s contract: no input is not an
 * error (nothing was requested), an unknown or disabled name fails loudly with the list of
 * valid names rather than silently falling back to the parent's model - the same
 * silent-inheritance bug `model_id` had before #28 fixed it.
 */
internal object SubAgentProfileResolver {
    sealed class Result {
        data object NotRequested : Result()
        data class Resolved(val profile: SubAgentProfile) : Result()
        data class Failed(val message: String) : Result()
    }

    /**
     * Profiles eligible for dispatch or for listing in `subagent_dispatch`'s description - a
     * disabled profile is neither resolvable nor discoverable, so it behaves exactly as if it
     * didn't exist. Shared by [resolve] and the tool description built in SubAgentTools.kt so
     * there's a single definition of "eligible" to test.
     */
    fun enabledProfiles(profiles: List<SubAgentProfile>): List<SubAgentProfile> =
        profiles.filter { it.enabled }

    /**
     * [agentName] null/blank -> [Result.NotRequested]. Otherwise matched case-insensitively by
     * [SubAgentProfile.name] against only the ENABLED profiles. More than one enabled profile
     * sharing a name (case-insensitively) is ambiguous and fails loudly naming the duplicate,
     * mirroring [SubAgentModelResolver]'s ambiguous-`model_id` handling - a sub-agent must never
     * silently run on whichever of two same-named profiles happened to come first.
     */
    fun resolve(agentName: String?, profiles: List<SubAgentProfile>): Result {
        if (agentName.isNullOrBlank()) return Result.NotRequested

        val enabled = enabledProfiles(profiles)
        val matches = enabled.filter { it.name.equals(agentName, ignoreCase = true) }
        if (matches.size > 1) {
            return Result.Failed(
                "agent \"$agentName\" matches multiple sub-agent profiles - rename one of these " +
                    "duplicates: " + matches.joinToString(", ") { it.name }
            )
        }
        val match = matches.firstOrNull()
        if (match != null) return Result.Resolved(match)

        return Result.Failed(
            if (enabled.isEmpty()) {
                "agent \"$agentName\" did not match any sub-agent profile, and no profiles are configured"
            } else {
                "agent \"$agentName\" did not match any enabled sub-agent profile. Available: " +
                    enabled.joinToString(", ") { it.name }
            }
        )
    }
}

/**
 * #36: combines `model_id`'s resolution with an `agent` profile's model - `model_id`
 * always wins when it resolved to something (or failed - a bad explicit model_id must surface,
 * not be papered over by falling back to the profile's model). Only when `model_id` was never
 * given ([SubAgentModelResolver.Result.Inherit]) does the profile's model get a chance, and only
 * if [profile] is non-null and its `modelId` is set - otherwise this is a no-op, exactly
 * preserving the behavior before named sub-agent profiles when no agent was requested. Split
 * out as a pure function (same rationale as [finishSubAgentWait]) so the precedence rule is
 * unit-testable without a live
 * [SubAgentEngine].
 */
internal fun resolveSubAgentModel(
    modelResolution: SubAgentModelResolver.Result,
    profile: SubAgentProfile?,
): SubAgentModelResolver.Result = when (modelResolution) {
    is SubAgentModelResolver.Result.Inherit ->
        profile?.modelId?.let { SubAgentModelResolver.Result.Resolved(it) } ?: modelResolution
    else -> modelResolution
}

/**
 * Phase 11 — sub-agent dispatch engine.
 *
 * The engine reuses the existing cron-headless dispatch pattern (mark conv headless,
 * sendMessage, await generation flow's terminal state). It deliberately does NOT
 * re-implement [me.rerere.rikkahub.data.ai.GenerationHandler] — that path is already
 * battle-tested and any duplicate would diverge.
 *
 * Recursion guard: SubAgentEngine refuses to dispatch if the calling conversation is
 * itself headless (i.e. we're already inside a sub-agent / cron / external-automation
 * run). The four `subagent_*` tools are also not registered for headless conversations
 * via the standard tool gating in [me.rerere.rikkahub.data.ai.tools.LocalTools] — but the
 * engine-level check is the load-bearing guard since a misconfigured assistant could
 * still try to call us. v1: no recursion.
 *
 * Concurrency caps:
 *  - Per-assistant cap from [me.rerere.rikkahub.data.model.Assistant.maxConcurrentSubAgents]
 *  - Global cap from [SubAgentDefaults.GLOBAL_CONCURRENCY_CAP]
 *  - Both enforced at dispatch entry — over-cap requests fail fast (background) or block
 *    up to 30s waiting for a slot before failing (foreground, per spec).
 */
class SubAgentEngine(
    private val registry: SubAgentRegistry,
    private val conversationRepo: ConversationRepository,
    private val settingsStore: SettingsStore,
    private val appScope: AppScope,
    /**
     * Phase 24 — unified AgentRun ledger writer. The [SubAgentRegistry] is in-memory only,
     * so a backgrounded sub-agent does NOT survive process death — its registry entry is
     * gone on restart. Writing each sub-agent run to the persistent ledger closes that gap:
     * a run left `running` when the process dies is flipped to `process_lost` by
     * [me.rerere.rikkahub.data.agentrun.AgentRunBootRecovery] on next start, so the user
     * (and `subagent_get`, via the ledger) can see what actually happened. No DI-cycle
     * risk: AgentRunRepository depends only on its DAO.
     */
    private val agentRunRepo: AgentRunRepository,
) {

    /**
     * [ChatService] is resolved lazily via Koin to break the construction cycle:
     *   - [ChatService] constructor takes [LocalTools]
     *   - [LocalTools] constructor takes [SubAgentEngine] (so subagent_dispatch can fire)
     *   - [SubAgentEngine] needs [ChatService] only at dispatch time (sendMessage), so
     *     eager constructor injection here would close the cycle.
     * Same lazy-Koin pattern as [me.rerere.rikkahub.workflow.execution.WorkflowEngine.localTools].
     * Verified post-DI-fix 2026-05-08 — installed APK reaches MainActivity without crash.
     */
    /** Serialises the cap check and the reservation (registry.addPending) of a dispatch. */
    private val admissionMutex = kotlinx.coroutines.sync.Mutex()

    private val chatService: ChatService by lazy {
        org.koin.java.KoinJavaComponent.getKoin().get<ChatService>()
    }

    private val toolApprovalPreferences: me.rerere.rikkahub.data.preferences.ToolApprovalPreferences by lazy {
        org.koin.java.KoinJavaComponent.getKoin().get()
    }

    /** The read-only web tools the live parent chat runs without asking (HeadlessConversations.SUBAGENT_INHERITABLE). */
    private suspend fun inheritableWebTools(parentChatId: String?): Set<String> {
        val parent = parentChatId
            ?.let { id -> runCatching { Uuid.parse(id) }.onFailure { me.rerere.rikkahub.data.ai.tools.logReadbackFailure(it) }.getOrNull() }
            ?: return emptySet()
        val yolo = runCatching { toolApprovalPreferences.currentYolo() }
            .onFailure { android.util.Log.w("SubAgentEngine", "yolo read failed; no inherited web tools", it) }
            .getOrDefault(false) &&
            // A parent turn the web companion started does not have his YOLO to pass on.
            !me.rerere.rikkahub.service.chat.WebCompanionTurns.isWebTurn(parent)
        return HeadlessConversations.SUBAGENT_INHERITABLE.filterTo(HashSet()) { tool ->
            yolo || me.rerere.rikkahub.data.ai.tools.ToolApprovalAllowList.isAllowedForChat(parent, tool)
        }
    }

    /**
     * Phase 24 — maps a sub-agent run id to its `agent_runs` ledger row id. Populated when
     * the run is dispatched, consulted by [executeRun] / [markTerminal] when transitioning
     * the ledger row, removed when the run reaches a terminal status. A run with no entry
     * here simply skips the ledger write (best-effort — the ledger never breaks a run).
     */
    private val ledgerIds = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** The provider slot of each run holding a slot ("local:" + id for a model on this phone). */
    private val providerKeys = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** What each run's live card row was fixed with at dispatch (ids, name); gone once it ended. */
    private val liveBases = java.util.concurrent.ConcurrentHashMap<String, MemberLive>()

    sealed class DispatchResult {
        /** [evidence]: what a finished foreground run actually did (null for a background ack). */
        data class Ok(val run: SubAgentRun, val evidence: SubAgentEvidence? = null) : DispatchResult()
        data class Reject(val error: String, val detail: String) : DispatchResult()
    }

    sealed class TeamResult {
        /** The joined result ([SubAgentTeam.envelope]); a background team's says "running". */
        data class Ok(val envelope: kotlinx.serialization.json.JsonObject) : TeamResult()
        data class Reject(val error: String, val detail: String) : TeamResult()
    }

    /** One member of a team: fixed at dispatch, admitted in order, run like any lone run. */
    private class TeamMember(
        val run: SubAgentRun,
        val request: SubAgentRequest,
        val plan: SubAgentChildPlan,
        val providerKey: String?,
    ) {
        /** Completed by the team's admission coordinator: true = it holds a slot now. */
        val gate = kotlinx.coroutines.CompletableDeferred<Boolean>()
        lateinit var job: kotlinx.coroutines.Job
    }

    private class TeamState(
        val teamId: String,
        val parentChatId: String?,
        /** The dispatching turn was not present ([parentNotPresent]): so is the join's turn. */
        val parentNotPresent: Boolean,
        val members: List<TeamMember>,
        val agentNames: Map<String, String>,
        val background: Boolean,
        val waitAny: Boolean,
    ) {
        val latch = TeamJoinLatch(members.size, firstWins = waitAny)
        val joined = kotlinx.coroutines.CompletableDeferred<Unit>()
    }

    /**
     * Dispatch a sub-agent. For foreground runs, blocks until terminal status; for
     * background, returns immediately with a PENDING-then-RUNNING run that the caller
     * can poll via subagent_get. [parentToolCallId] ties the run to the call's in-chat card.
     */
    suspend fun dispatch(
        parentAssistantId: String,
        parentChatId: String?,
        request: SubAgentRequest,
        parentToolCallId: String? = null,
        /** The run's id, chosen by a caller that names it before it starts (a board claim, B7); null: a new one. */
        presetRunId: String? = null,
    ): DispatchResult = withContext(Dispatchers.Default) {
        // Recursion guard: if the caller is in a headless context already (cron job /
        // workflow / another sub-agent), reject. v1 does not allow nested sub-agents.
        if (callerIsHeadless(parentChatId)) {
            return@withContext DispatchResult.Reject(
                "no_recursion",
                "sub-agent dispatch is not allowed from inside another headless run"
            )
        }
        val validation = SubAgentRequestValidator.validate(request)
        if (validation is SubAgentRequestValidator.Result.Reject) {
            return@withContext DispatchResult.Reject(validation.error, validation.detail)
        }
        val validated = (validation as SubAgentRequestValidator.Result.Ok).request
        val notPresent = parentNotPresent(parentChatId)

        // The roster entry is resolved and snapshotted HERE, once: an edit while the run works
        // changes nothing about it.
        val settings = settingsStore.settingsFlowRaw.first()
        val parent = parentAssistantOf(parentAssistantId, settings)
            ?: return@withContext DispatchResult.Reject("bad_parent", "bad parent assistant id")
        val plan = when (val planned = SubAgentOverlay.plan(validated, parent, settings.assistants, settings.providers)) {
            is SubAgentOverlay.Result.Failed -> return@withContext DispatchResult.Reject(planned.error, planned.message)
            is SubAgentOverlay.Result.Ok -> planned.plan
        }
        // An agent he set to "only when I name it": the lead may not send it work on its own.
        CrewSeats.onlyWhenNamedRefusal(plan.profile, ownerLastText(parentChatId))
            ?.let { return@withContext DispatchResult.Reject(MENTION_ONLY_ERROR, it) }
        val cleaned = SubAgentOverlay.withPlan(validated, plan)

        // Aggregate DAILY TOKEN BUDGET first: concurrency caps
        // bound parallelism, not cost. Usage is summed from the ledger metadata of today's
        // sub-agent runs plus the runs still working; a runaway fan-out stops here even if slots are free.
        budgetRejection()?.let { (error, detail) -> return@withContext DispatchResult.Reject(error, detail) }
        // A crew chat past its daily limit starts no more helpers.
        crewRefusal(parentChatId)?.let { return@withContext DispatchResult.Reject(SubAgentSpend.CREW_BUDGET_ERROR, it) }

        // Concurrency cap: bounded ADMISSION WAIT instead of instant rejection. A foreground
        // caller waits for a slot (the user is waiting on the result anyway); a background
        // caller gets a short wait so its ack stays prompt, then rejects.
        val perAssistantCap = currentAssistantCap(parent)
        val providerKey = providerKeyOf(plan, settings)
        val admissionDeadline = System.currentTimeMillis() +
            if (cleaned.runInBackground) {
                SubAgentDefaults.ADMISSION_WAIT_BACKGROUND_MS
            } else {
                SubAgentDefaults.ADMISSION_WAIT_FOREGROUND_MS
            }
        val runId = presetRunId ?: Uuid.random().toString()
        val now = System.currentTimeMillis()
        val initialRun = SubAgentRun(
            id = runId,
            parentChatId = parentChatId,
            parentAssistantId = parentAssistantId,
            label = cleaned.label?.takeIf { it.isNotBlank() } ?: plan.agentName ?: cleaned.task.take(60),
            task = cleaned.task,
            modelId = cleaned.modelId,
            tools = cleaned.tools,
            runInBackground = cleaned.runInBackground,
            noResult = cleaned.noResult,
            timeoutSeconds = cleaned.timeoutSeconds,
            maxTrips = cleaned.maxTrips,
            status = SubAgentStatus.PENDING,
            startedAtMs = now,
            agentId = plan.agentId,
            parentToolCallId = parentToolCallId,
        )
        var waitReason: String? = null
        while (true) {
            // Check and reserve together: background dispatches overlap, and a
            // check-then-add could let two of them past a full cap.
            val admitted = admissionMutex.withLock {
                when (val decision = SubAgentTeam.admission(activeSlots(), parentAssistantId, providerKey, perAssistantCap)) {
                    is SubAgentTeam.Admission.Admit -> {
                        registry.addPending(initialRun)
                        providerKey?.let { providerKeys[runId] = it }
                        true
                    }
                    is SubAgentTeam.Admission.Wait -> {
                        waitReason = decision.reason
                        false
                    }
                }
            }
            if (admitted) break
            if (System.currentTimeMillis() >= admissionDeadline) {
                val reason = waitReason ?: "assistant_cap_reached"
                return@withContext DispatchResult.Reject(reason, capDetail(reason, perAssistantCap))
            }
            kotlinx.coroutines.delay(SubAgentDefaults.ADMISSION_POLL_MS)
        }

        // Phase 24 — open the cross-pillar ledger row. domain_id is the sub-agent run id.
        // The row starts in `queued` (the execution coroutine hasn't been launched yet);
        // executeRun() flips it to `running`. If the process dies before then, boot
        // recovery flips the stranded `queued` row to `process_lost`.
        openLedgerRow(initialRun)
        publishLive(initialRun, plan, queued = false)

        val executionJob = appScope.launch(Dispatchers.IO) {
            executeRun(runId, parentAssistantId, parentChatId, cleaned, plan, notPresent)
        }
        registry.setJob(runId, executionJob)
        executionJob.invokeOnCompletion { finalizeIfUnstarted(runId) }

        if (cleaned.runInBackground) {
            // Return immediately; final status delivered via registry observation.
            DispatchResult.Ok(registry.get(runId) ?: initialRun)
        } else {
            // Foreground — block until terminal.
            try {
                executionJob.join()
            } catch (t: Throwable) {
                // The caller's tool coroutine can be cancelled by the turn's
                // wall-clock budget; the run itself lives on appScope, so without this it
                // kept burning tokens (up to its own timeout) with its result dropped.
                if (!executionJob.isCompleted) {
                    runCatching { registry.requestCancel(runId) }
                        .onFailure { Log.w(TAG, "foreground cancel propagation failed for $runId", it) }
                }
                Log.w(TAG, "foreground sub-agent join failed for $runId", t)
            }
            val finished = registry.get(runId) ?: initialRun
            DispatchResult.Ok(finished, evidenceFor(finished))
        }
    }

    /**
     * Dispatch a TEAM: [requests] run in parallel as one call. One team id ([teamId], the call's
     * id), one admission pass under the same mutex and caps as a lone dispatch (members past the
     * cap wait QUEUED, in order, instead of being rejected), one joined result. Foreground waits
     * for the join (all, or with [waitAny] the first member to succeed, the rest stopped);
     * background returns at once and the member that completes the join posts ONE parent message
     * with every member's result.
     */
    suspend fun dispatchTeam(
        parentAssistantId: String,
        parentChatId: String?,
        teamId: String,
        parentToolCallId: String?,
        requests: List<SubAgentRequest>,
        waitAny: Boolean,
        /** When the call's tool envelope ends, in elapsedRealtime (null: unknown); a foreground join ends a minute before. */
        envelopeEndsAtElapsedMs: Long? = null,
        /** He said "Carry on anyway" past the crew chat's daily limit: this team may spend. */
        budgetWaived: Boolean = false,
        /**
         * Each member's run id, in [requests] order, chosen by a caller that names the runs before
         * they start (the crew task claims its board rows for them, B7 §5.1); null: new ones.
         */
        runIds: List<String>? = null,
        /** He started a crew task ("Crew task:"): his consent for its seats to work, "only when named" ones too (B7 §5.2). */
        ownerConsent: Boolean = false,
    ): TeamResult = withContext(Dispatchers.Default) {
        startTeam(parentAssistantId, parentChatId, teamId, parentToolCallId, requests, waitAny, envelopeEndsAtElapsedMs, budgetWaived, runIds, ownerConsent)
    }

    private suspend fun startTeam(
        parentAssistantId: String,
        parentChatId: String?,
        teamId: String,
        parentToolCallId: String?,
        requests: List<SubAgentRequest>,
        waitAny: Boolean,
        envelopeEndsAtElapsedMs: Long?,
        budgetWaived: Boolean,
        runIds: List<String>?,
        ownerConsent: Boolean,
    ): TeamResult {
        if (callerIsHeadless(parentChatId)) {
            return TeamResult.Reject("no_recursion", "sub-agent dispatch is not allowed from inside another headless run")
        }
        if (requests.isEmpty() || requests.size > SubAgentTeam.MAX_MEMBERS) {
            return TeamResult.Reject("invalid_tasks", "tasks takes 1-${SubAgentTeam.MAX_MEMBERS} entries; got ${requests.size}")
        }
        if (runIds != null && (runIds.size != requests.size || runIds.toSet().size != runIds.size)) {
            return TeamResult.Reject("invalid_run_ids", "one distinct run id per member; got ${runIds.size} for ${requests.size}")
        }
        val notPresent = parentNotPresent(parentChatId)
        val settings = settingsStore.settingsFlowRaw.first()
        val parent = parentAssistantOf(parentAssistantId, settings)
            ?: return TeamResult.Reject("bad_parent", "bad parent assistant id")
        val ownerText = ownerLastText(parentChatId)
        val planned = requests.mapIndexed { index, request ->
            val validated = when (val validation = SubAgentRequestValidator.validate(request)) {
                is SubAgentRequestValidator.Result.Reject ->
                    return TeamResult.Reject(validation.error, "tasks[$index]: ${validation.detail}")
                is SubAgentRequestValidator.Result.Ok -> validation.request
            }
            when (val plan = SubAgentOverlay.plan(validated, parent, settings.assistants, settings.providers)) {
                is SubAgentOverlay.Result.Failed -> return TeamResult.Reject(plan.error, "tasks[$index]: ${plan.message}")
                is SubAgentOverlay.Result.Ok -> {
                    CrewSeats.onlyWhenNamedRefusal(plan.plan.profile, ownerText, ownerConsent)
                        ?.let { return TeamResult.Reject(MENTION_ONLY_ERROR, "tasks[$index]: $it") }
                    SubAgentOverlay.withPlan(validated, plan.plan) to plan.plan
                }
            }
        }
        budgetRejection()?.let { (error, detail) -> return TeamResult.Reject(error, detail) }
        if (!budgetWaived) crewRefusal(parentChatId)?.let { return TeamResult.Reject(SubAgentSpend.CREW_BUDGET_ERROR, it) }

        val perAssistantCap = currentAssistantCap(parent)
        val now = System.currentTimeMillis()
        val members = planned.mapIndexed { index, (request, plan) ->
            TeamMember(
                run = SubAgentRun(
                    id = runIds?.get(index) ?: Uuid.random().toString(),
                    parentChatId = parentChatId,
                    parentAssistantId = parentAssistantId,
                    label = request.label?.takeIf { it.isNotBlank() } ?: plan.agentName ?: request.task.take(60),
                    task = request.task,
                    modelId = request.modelId,
                    tools = request.tools,
                    runInBackground = request.runInBackground,
                    noResult = request.noResult,
                    timeoutSeconds = request.timeoutSeconds,
                    maxTrips = request.maxTrips,
                    status = SubAgentStatus.PENDING,
                    startedAtMs = now,
                    teamId = teamId,
                    agentId = plan.agentId,
                    parentToolCallId = parentToolCallId,
                ),
                request = request,
                plan = plan,
                providerKey = providerKeyOf(plan, settings),
            )
        }
        val team = TeamState(
            teamId = teamId,
            parentChatId = parentChatId,
            parentNotPresent = notPresent,
            members = members,
            agentNames = members.mapNotNull { m -> m.plan.agentName?.let { m.run.id to it } }.toMap(),
            background = members.first().request.runInBackground,
            waitAny = waitAny,
        )
        // Every member is listed at once (queued: visible and cancellable, not holding a slot),
        // with its ledger row and its card row, then started; each waits for its turn.
        members.forEach { member ->
            registry.addQueued(member.run)
            openLedgerRow(member.run)
            publishLive(member.run, member.plan, queued = true)
        }
        members.forEach { member ->
            member.job = appScope.launch(Dispatchers.IO) { runTeamMember(member, parentAssistantId, parentChatId, notPresent) }
            registry.setJob(member.run.id, member.job)
            member.job.invokeOnCompletion { onMemberDone(team, member.run.id) }
        }
        appScope.launch(Dispatchers.Default) { admitInOrder(team, parentAssistantId, perAssistantCap, now) }

        if (team.background) return TeamResult.Ok(teamEnvelope(team, withEvidence = false))
        val joined = try {
            withTimeoutOrNull(teamForegroundWaitMs(envelopeEndsAtElapsedMs, android.os.SystemClock.elapsedRealtime())) { team.joined.await() }
        } catch (t: Throwable) {
            // The call itself was stopped (Stop, or the turn's budget): its members stop too.
            members.forEach { member ->
                runCatching { registry.requestCancel(member.run.id) }
                    .onFailure { Log.w(TAG, "team cancel propagation failed for ${member.run.id}", it) }
            }
            Log.w(TAG, "foreground team $teamId join failed", t)
            throw t
        }
        // Out of time: the members still working stop and what finished comes back.
        if (waitAny || joined == null) stopRest(team)
        return TeamResult.Ok(teamEnvelope(team, withEvidence = true))
    }

    /**
     * Admits a team's members one after another, in task order, through the same mutex and caps
     * as a lone dispatch. A member past a cap waits its turn (QUEUED) instead of being rejected;
     * one still waiting at [startedAtMs] + the foreground admission window fails "no free slot".
     */
    private suspend fun admitInOrder(team: TeamState, parentAssistantId: String, perAssistantCap: Int, startedAtMs: Long) {
        val deadline = startedAtMs + SubAgentDefaults.ADMISSION_WAIT_FOREGROUND_MS
        try {
            for (member in team.members) {
                var admitted = false
                while (member.job.isActive) {
                    admitted = admissionMutex.withLock {
                        // Re-checked under the lock: a member stopped while queued never takes a slot.
                        if (!member.job.isActive) return@withLock false
                        val decision = SubAgentTeam.admission(activeSlots(), parentAssistantId, member.providerKey, perAssistantCap)
                        if (decision is SubAgentTeam.Admission.Admit) {
                            registry.admit(member.run.id)
                            member.providerKey?.let { providerKeys[member.run.id] = it }
                            true
                        } else {
                            false
                        }
                    }
                    if (admitted || System.currentTimeMillis() >= deadline) break
                    kotlinx.coroutines.delay(SubAgentDefaults.ADMISSION_POLL_MS)
                }
                member.gate.complete(admitted)
            }
        } finally {
            // Whatever stopped the coordinator, no member is left waiting on a gate forever.
            team.members.forEach { it.gate.complete(false) }
        }
    }

    private suspend fun runTeamMember(member: TeamMember, parentAssistantId: String, parentChatId: String?, parentNotPresent: Boolean) {
        val runId = member.run.id
        val admitted = try {
            member.gate.await()
        } catch (c: kotlinx.coroutines.CancellationException) {
            withContext(NonCancellable) { abandonQueued(runId, SubAgentStatus.CANCELLED, "stopped before it started") }
            throw c
        }
        if (!admitted) {
            abandonQueued(
                runId,
                SubAgentStatus.FAILED,
                "no free slot: waited ${SubAgentDefaults.ADMISSION_WAIT_FOREGROUND_MS / 60_000} minutes behind other sub-agents",
            )
            return
        }
        executeRun(runId, parentAssistantId, parentChatId, member.request, member.plan, parentNotPresent)
    }

    /** A queued member that never started: out of the queue, terminal, its card row closed. */
    private suspend fun abandonQueued(runId: String, status: SubAgentStatus, error: String) {
        registry.admit(runId)
        markTerminal(runId, status, error)
        providerKeys.remove(runId)
        registry.clearJob(runId)
        publishFinal(runId, emptyList())
    }

    /**
     * A run's job ended without its body ever running (stopped before the coroutine started):
     * its own cleanup never ran either, so the run is closed here instead of staying PENDING.
     * Called from completion handlers: synchronous for the registry and the card, the ledger
     * write launched.
     */
    private fun finalizeIfUnstarted(runId: String) {
        if (registry.get(runId)?.status != SubAgentStatus.PENDING) return
        val reason = "stopped before it started"
        registry.admit(runId)
        registry.update(runId) {
            it.copy(status = SubAgentStatus.CANCELLED, error = reason, finishedAtMs = System.currentTimeMillis())
        }
        registry.clearJob(runId)
        providerKeys.remove(runId)
        publishFinal(runId, emptyList())
        ledgerIds.remove(runId)?.let { ledgerId ->
            appScope.launch(Dispatchers.IO) { agentRunRepo.markTerminal(ledgerId, AgentRunStatus.cancelled, reason) }
        }
    }

    /** Runs in a member job's completion handler: fast, never throws. The latch picks one poster. */
    private fun onMemberDone(team: TeamState, runId: String) {
        finalizeIfUnstarted(runId)
        val succeeded = registry.get(runId)?.status == SubAgentStatus.SUCCEEDED
        if (!team.latch.arrive(succeeded)) return
        team.joined.complete(Unit)
        if (team.background) appScope.launch(Dispatchers.IO) { postTeamJoin(team) }
    }

    /** With wait "any": the first good answer is in, the others stop (and are waited for briefly). */
    private suspend fun stopRest(team: TeamState) {
        team.members.forEach { member ->
            val status = registry.get(member.run.id)?.status
            if (status == SubAgentStatus.PENDING || status == SubAgentStatus.RUNNING) registry.requestCancel(member.run.id)
        }
        withTimeoutOrNull(STOP_REST_WAIT_MS) { team.members.forEach { it.job.join() } }
    }

    private suspend fun teamEnvelope(team: TeamState, withEvidence: Boolean): kotlinx.serialization.json.JsonObject {
        val runs = team.members.map { registry.get(it.run.id) ?: it.run }
        val evidence = if (withEvidence) runs.associate { it.id to evidenceFor(it) } else emptyMap()
        return SubAgentTeam.envelope(team.teamId, runs, evidence, team.agentNames, team.waitAny, System.currentTimeMillis())
    }

    /**
     * A background team's ONE wake: every member's result as one parent message (N typed parts,
     * each keeping its requester so a room routes it), instead of N messages and N parent turns.
     */
    private suspend fun postTeamJoin(team: TeamState) {
        try {
            if (team.waitAny) stopRest(team)
            val parentUuid = team.parentChatId
                ?.let { id -> runCatching { Uuid.parse(id) }.onFailure { Log.w(TAG, "bad parent chat id $id", it) }.getOrNull() }
                ?: return
            if (HeadlessConversations.isHeadless(parentUuid)) return
            val runs = team.members.map { registry.get(it.run.id) ?: it.run }
            if (!shouldPostTeamJoin(runs)) return
            val parts = SubAgentTeam.joinParts(
                runs,
                runs.associate { it.id to evidenceFor(it) },
                team.agentNames,
                System.currentTimeMillis(),
            )
            withTimeoutOrNull(PARENT_IDLE_WAIT_MS) {
                chatService.getGenerationJobStateFlow(parentUuid).first { it == null }
                Unit
            }
            // He deleted the chat meanwhile: the join goes nowhere.
            if (!chatService.takesLateResults(parentUuid)) {
                Log.i(TAG, "team ${team.teamId}: parent $parentUuid is deleted; its join is dropped")
                return
            }
            chatService.sendMessage(parentUuid, parts, notPresent = team.parentNotPresent)
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (e: Exception) {
            Log.w(TAG, "failed to post team ${team.teamId} results to its parent", e)
        }
    }

    /** subagent_dispatch with task_id: the run it started and the board row it claimed, or why not. */
    sealed class BoardResult {
        data class Ok(val run: SubAgentRun, val taskId: String) : BoardResult()
        data class Reject(val error: String, val detail: String) : BoardResult()
    }

    /** The room board, resolved lazily like [chatService] (rooms sit above this engine). Null: no board. */
    private val roomTaskStore: me.rerere.rikkahub.room.RoomTaskStore? by lazy {
        runCatching { org.koin.java.KoinJavaComponent.getKoin().get<me.rerere.rikkahub.room.RoomTaskStore>() }
            .onFailure { Log.w(TAG, "room board unavailable", it) }
            .getOrNull()
    }

    /**
     * subagent_dispatch with `task_id` (B7, replacing room_delegate): hands one item on the calling
     * crew chat's board to a helper. Only a crew chat with a board (work mode, or while its crew task
     * runs); the helper always works in the background. The claim names the run before it starts
     * ([me.rerere.rikkahub.room.RoomDelegation]: work that is free, or the caller's own claim with no
     * run yet), a run that cannot start releases it, and the run's result settles the row when the
     * room next reconciles its workers. Its result posts to the chat as any background run's does.
     */
    suspend fun dispatchForBoardItem(
        parentAssistantId: String,
        parentChatId: String?,
        taskId: String,
        request: SubAgentRequest,
        parentToolCallId: String? = null,
    ): BoardResult {
        val chat = parentChatId
            ?.let { id -> runCatching { Uuid.parse(id) }.onFailure { me.rerere.rikkahub.data.ai.tools.logReadbackFailure(it) }.getOrNull() }
            ?: return BoardResult.Reject(NO_BOARD_ERROR, "task_id hands an item on a crew chat's board to a helper; this call has no chat")
        val conversation = chatService.getConversationFlow(chat).value
        if (!conversation.roomMode.isRoom || !conversation.roomConfig.carriesWork()) {
            return BoardResult.Reject(
                NO_BOARD_ERROR,
                "task_id works only in a crew chat with a board (work mode, or while its crew task runs); dispatch without it here",
            )
        }
        val store = roomTaskStore ?: return BoardResult.Reject(NO_BOARD_ERROR, "the board is unavailable")
        val id = store.resolveId(chat.toString(), taskId)
        val row = store.find(id)?.takeIf { it.conversationId == chat.toString() }
            ?: return BoardResult.Reject("unknown_task", "$taskId is not on this chat's board; read it with room_board")
        var started: SubAgentRun? = null
        var refused: DispatchResult.Reject? = null
        val delegated = me.rerere.rikkahub.room.RoomDelegation(store).delegate(row.id, parentAssistantId, leaseMs = BOARD_LEASE_MS) { runId ->
            when (val result = dispatch(parentAssistantId, chat.toString(), request.copy(runInBackground = true), parentToolCallId, presetRunId = runId)) {
                is DispatchResult.Ok -> {
                    started = result.run
                    result.run.id
                }
                is DispatchResult.Reject -> {
                    refused = result
                    null
                }
            }
        }
        val run = started
        val refusal = refused
        // The crew task's item knows its run, so its proof is read from the run, not from the
        // dispatch call that started it (B7 fix round).
        if (delegated && run != null) {
            chatService.updateConversationState(chat) { conv ->
                val task = conv.roomConfig.teamTask ?: return@updateConversationState conv
                val item = task.items[row.id] ?: return@updateConversationState conv
                conv.copy(
                    roomConfig = conv.roomConfig.copy(
                        teamTask = task.copy(items = task.items + (row.id to item.copy(runId = run.id, evidence = emptyList(), proofTools = emptyList()))),
                    ),
                )
            }
        }
        return when {
            delegated && run != null -> BoardResult.Ok(run, row.id)
            refusal != null -> BoardResult.Reject(refusal.error, refusal.detail)
            else -> BoardResult.Reject("not_claimable", "$taskId is held by someone else, closed, or already has a helper")
        }
    }

    /**
     * RT-T: the dispatching chat, when its grants may cover this helper's Termux commands
     * ([HelperShell]): a turn he is present for, a scope that has the shell (the narrow default, or
     * a list naming it), and a grant there now. Null: the helper has no shell.
     */
    private suspend fun helperShellFrom(parentChatId: String?, plan: SubAgentChildPlan, parentNotPresent: Boolean): Uuid? {
        if (parentNotPresent) return null
        if (plan.tools != null && HelperShell.TOOL !in plan.tools) return null
        val parent = parentChatId
            ?.let { id -> runCatching { Uuid.parse(id) }.onFailure { me.rerere.rikkahub.data.ai.tools.logReadbackFailure(it) }.getOrNull() }
            ?: return null
        val always = cancellableCatching { toolApprovalPreferences.hasAlwaysGrant(HelperShell.TOOL) }
            .onFailure { Log.w(TAG, "always-grant read failed; the helper's shell gets no stored grant", it) }
            .getOrDefault(false)
        return parent.takeIf { HelperShell.grantExists(it, always) }
    }

    /**
     * The text of his own last message in the dispatching chat, or null when there is none. A
     * helper's result or an app-written message after it is not his and does not hide the names
     * he typed.
     */
    private fun ownerLastText(parentChatId: String?): String? {
        val parentUuid = parentChatId
            ?.let { id -> runCatching { Uuid.parse(id) }.onFailure { me.rerere.rikkahub.data.ai.tools.logReadbackFailure(it) }.getOrNull() }
            ?: return null
        return chatService.getConversationFlow(parentUuid).value.currentMessages
            .lastOrNull { me.rerere.rikkahub.room.RoomProjection.isOwnerTurn(it) }
            ?.toText()
    }

    /**
     * The dispatching turn is one he is not present for (a group's Telegram message, a turn the app
     * started: [HeadlessConversations.inAppTurn]), or, failing closed, its chat is bound to someone
     * else's Telegram chat. Read at dispatch, while that turn runs; the run's report (or a team's
     * join) then runs not present too, so it can't reach My servers, writes or keys. In memory only:
     * a report is never kept across a restart.
     */
    private suspend fun parentNotPresent(parentChatId: String?): Boolean {
        val parentUuid = parentChatId
            ?.let { id -> runCatching { Uuid.parse(id) }.onFailure { me.rerere.rikkahub.data.ai.tools.logReadbackFailure(it) }.getOrNull() }
            ?: return false
        return HeadlessConversations.inAppTurn(parentUuid) ||
            me.rerere.rikkahub.data.ai.tools.boundToOthersTelegramChat(parentUuid)
    }

    /** A parent run nobody watches. His own channels (Telegram) are headless but may dispatch. */
    private fun callerIsHeadless(parentChatId: String?): Boolean {
        val parentUuid = parentChatId
            ?.let { id -> runCatching { Uuid.parse(id) }.onFailure { me.rerere.rikkahub.data.ai.tools.logReadbackFailure(it) }.getOrNull() }
            ?: return false
        return HeadlessConversations.isHeadless(parentUuid) && !HeadlessConversations.isOwnerChannel(parentUuid)
    }

    /** The lead, or a blank one with its id when the id is valid but unknown (legacy callers). */
    private fun parentAssistantOf(
        parentAssistantId: String,
        settings: me.rerere.rikkahub.data.datastore.Settings,
    ): me.rerere.rikkahub.data.model.Assistant? {
        val id = runCatching { Uuid.parse(parentAssistantId) }
            .onFailure { Log.w(TAG, "bad parent assistant id '$parentAssistantId'", it) }
            .getOrNull() ?: return null
        return settings.assistants.firstOrNull { it.id == id } ?: me.rerere.rikkahub.data.model.Assistant(id = id)
    }

    /**
     * Today's ledger usage plus every child still working; a rejection when the day is used up
     * (tokens, or money on models paid per token), or when the ledger could not be read.
     */
    private suspend fun budgetRejection(): Pair<String, String>? =
        SubAgentBudget.admission(SubAgentBudget.usedToday(agentRunRepo))

    /** Why the dispatching crew chat may start no helper now (its daily limit is used up), or null. */
    private suspend fun crewRefusal(parentChatId: String?): String? {
        val parent = parentChatId ?: return null
        val sink = SubAgentSpend.sink ?: return null
        // The helpers it started that still work count too: they are booked only when they end.
        val inFlight = SubAgentSpend.inFlightSpend(registry.activeRuns(), parent, SubAgentBudget.live::spendOf)
        return cancellableCatching { sink.refusal(parent, inFlight) }
            .onFailure { Log.w(TAG, "crew budget read failed for $parent; the helper may start", it) }
            .getOrNull()
    }

    /** Runs whose spend went into their crew chat already: a run that failed after its stamp stamps again. */
    private val crewBooked: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** The run's assistant messages into its crew chat's spend today, once per run; a failure only logs. */
    private suspend fun bookToCrew(runId: String, selected: List<UIMessage>) {
        val parent = registry.get(runId)?.parentChatId ?: return
        val sink = SubAgentSpend.sink ?: return
        if (!crewBooked.add(runId)) return
        cancellableCatching { sink.book(parent, selected.filter { it.role == MessageRole.ASSISTANT }) }
            .onFailure { Log.w(TAG, "crew spend booking failed for $runId", it) }
    }

    private fun activeSlots(): List<SubAgentTeam.ActiveSlot> =
        registry.activeRuns().map { SubAgentTeam.ActiveSlot(it.parentAssistantId, providerKeys[it.id]) }

    private fun capDetail(reason: String, perAssistantCap: Int): String = when (reason) {
        "global_cap_reached" -> "max " + SubAgentDefaults.GLOBAL_CONCURRENCY_CAP +
            " concurrent sub-agents across all assistants (waited for a slot)"
        "provider_busy" -> "a model on this phone or network runs one sub-agent at a time (waited for a slot)"
        else -> "this assistant's max_concurrent_sub_agents cap of $perAssistantCap is reached (waited for a slot)"
    }

    /** Which provider the run's model is on (its slot key), or null when unknown. */
    private fun providerKeyOf(plan: SubAgentChildPlan, settings: me.rerere.rikkahub.data.datastore.Settings): String? {
        val modelId = plan.chatModelId
            ?: settings.assistants.firstOrNull { it.id == plan.childAssistantId }?.chatModelId
            ?: settings.chatModelId
        val model = settings.findModelById(modelId) ?: return null
        return SubAgentTeam.providerSlotKey(model.findProvider(settings.providers))
    }

    private suspend fun openLedgerRow(run: SubAgentRun) {
        ledgerIds[run.id] = agentRunRepo.open(
            kind = AgentRunKind.SubAgent,
            domainId = run.id,
            parentRunId = run.parentChatId,
            status = AgentRunStatus.queued,
            metadata = SubAgentTeam.ledgerMetadata(run),
        )
    }

    private suspend fun currentAssistantCap(parent: me.rerere.rikkahub.data.model.Assistant): Int {
        val settings = settingsStore.settingsFlowRaw.first()
        val asst = settings.assistants.firstOrNull { it.id == parent.id }
            ?: return SubAgentDefaults.MAX_PER_ASSISTANT_CAP
        return asst.maxConcurrentSubAgents.coerceIn(
            SubAgentDefaults.MIN_PER_ASSISTANT_CAP,
            SubAgentDefaults.MAX_PER_ASSISTANT_CAP,
        )
    }

    // ---- Live card ----

    private fun publishLive(run: SubAgentRun, plan: SubAgentChildPlan, queued: Boolean) {
        val base = MemberLive(
            runId = run.id,
            teamId = run.teamId,
            parentToolCallId = run.parentToolCallId,
            parentConversationId = run.parentChatId,
            agentId = plan.agentId,
            agentName = plan.agentName ?: run.label,
            state = if (queued) me.rerere.rikkahub.room.MemberState.QUEUED else me.rerere.rikkahub.room.MemberState.THINKING,
            startedAtMs = run.startedAtMs,
        )
        liveBases[run.id] = base
        SubAgentLive.publish(base)
    }

    /**
     * Checks the child chat every [SubAgentLive.SAMPLE_MS] and publishes the run's card row only
     * when something changed (its messages, status, base row or token count): reducing and
     * pricing every 300 ms per working child was about 20 rows a second for a 6-member team.
     * Cancelled by executeRun's finally, which also publishes the final row.
     */
    private fun startLiveSampler(runId: String, childId: Uuid): kotlinx.coroutines.Job {
        liveBases.computeIfPresent(runId) { _, base ->
            base.copy(childConversationId = childId.toString(), startedAtMs = System.currentTimeMillis())
        }
        return appScope.launch(Dispatchers.Default) {
            val flow = chatService.getConversationFlow(childId)
            var lastMessages: List<UIMessage>? = null
            var lastStatus: SubAgentStatus? = null
            var lastBase: MemberLive? = null
            var lastTokens = -1L
            while (true) {
                val base = liveBases[runId] ?: break
                val messages = flow.value.currentMessages
                val status = registry.get(runId)?.status ?: SubAgentStatus.RUNNING
                val tokens = SubAgentChildren.tokensOf(childId)
                if (messages !== lastMessages || status != lastStatus || base != lastBase || tokens != lastTokens) {
                    lastMessages = messages
                    lastStatus = status
                    lastBase = base
                    lastTokens = tokens
                    SubAgentLive.publish(
                        SubAgentLiveReducer.reduce(
                            base = base,
                            messages = messages,
                            status = status,
                            reportedTokens = tokens,
                            costUsd = costOf(messages),
                            nowMs = System.currentTimeMillis(),
                        ),
                    )
                }
                kotlinx.coroutines.delay(SubAgentLive.SAMPLE_MS)
            }
        }
    }

    private fun liveNameOf(runId: String): String? = liveBases[runId]?.agentName

    /** The run's last card row (DONE / FAILED / STOPPED, with its end time); kept ~10 minutes. */
    private fun publishFinal(runId: String, messages: List<UIMessage>) {
        val base = liveBases.remove(runId) ?: return
        val run = registry.get(runId)
        SubAgentLive.publish(
            SubAgentLiveReducer.reduce(
                base = base,
                messages = messages,
                status = run?.status ?: SubAgentStatus.FAILED,
                reportedTokens = (run?.tokensIn ?: 0L) + (run?.tokensOut ?: 0L),
                costUsd = costOf(messages),
                nowMs = System.currentTimeMillis(),
            ),
        )
    }

    private fun costOf(messages: List<UIMessage>): Double? {
        if (messages.none { it.usage != null }) return null
        val settings = settingsStore.settingsFlow.value
        return me.rerere.rikkahub.data.ai.cost.conversationCost(messages) { id -> settings.findModelById(id) }?.usd
    }

    /** What a finished run actually ran, read from its child chat; empty when it has none. (The crew task's proof reads it, B7.) */
    internal suspend fun evidenceFor(run: SubAgentRun): SubAgentEvidence {
        val childId = run.childConversationId
            ?.let { id -> runCatching { Uuid.parse(id) }.onFailure { Log.w(TAG, "bad child chat id $id", it) }.getOrNull() }
            ?: return SubAgentEvidence.EMPTY
        return try {
            conversationRepo.getConversationById(childId)?.currentMessages?.let { SubAgentEvidence.of(it) }
                ?: SubAgentEvidence.EMPTY
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (e: Exception) {
            Log.w(TAG, "evidence read failed for ${run.id}", e)
            SubAgentEvidence.EMPTY
        }
    }

    private suspend fun executeRun(
        runId: String,
        parentAssistantId: String,
        parentChatId: String?,
        request: SubAgentRequest,
        plan: SubAgentChildPlan,
        /** The dispatching turn was not present ([parentNotPresent]): so is the report's turn. */
        parentNotPresent: Boolean,
    ) {
        registry.update(runId) { it.copy(status = SubAgentStatus.RUNNING) }
        ledgerIds[runId]?.let { agentRunRepo.setStatus(it, AgentRunStatus.running) }

        // The setup below (settings read, profile/model resolution,
        // conversation insert + init, runtime limits, tool scopes) used to run OUTSIDE any
        // guard: a throw there escaped executeRun entirely, leaving the registry row stuck
        // RUNNING, the ledger open and the run's quota slot leaked. One guard now covers
        // setup and steady state; its finally runs the same cleanup for both, and the
        // early-return paths also clear the registry job entry.
        var conv: Conversation? = null
        var referenced = false
        var liveSampler: kotlinx.coroutines.Job? = null
        try {
            val parentAsstUuid = runCatching { Uuid.parse(parentAssistantId) }.onFailure { me.rerere.rikkahub.data.ai.tools.logReadbackFailure(it) }.getOrNull()
                ?: run {
                    markTerminal(runId, SubAgentStatus.FAILED, "bad parent assistant id")
                    notifyParentIfBackground(parentChatId, registry.get(runId), parentNotPresent)
                    return
                }
            val settings = settingsStore.settingsFlowRaw.first()
            // The agent, its model and its persona were resolved and snapshotted at dispatch
            // (SubAgentOverlay.plan). An assistant it runs as that was deleted since then fails
            // the run loudly instead of running as someone else.
            if (plan.childAssistantId != parentAsstUuid && settings.assistants.none { it.id == plan.childAssistantId }) {
                markTerminal(runId, SubAgentStatus.FAILED, "the assistant this sub-agent runs as no longer exists")
                notifyParentIfBackground(parentChatId, registry.get(runId), parentNotPresent)
                return
            }
            val resolvedChatModelId = plan.chatModelId
            // The run's own system_prompt is APPLIED, not just echoed: it is
            // prepended to the task text with the same technique as the wrap-up instruction
            // below. The agent's own instructions are the child's SYSTEM prompt instead
            // (plan.systemPrompt, stable per agent, so its runs share a cached prefix).
            val effectiveTask = buildString {
                request.systemPrompt?.trim()?.takeIf { it.isNotEmpty() }?.let {
                    append(it)
                    append("\n\n")
                }
                append(request.task)
            }
            // An incognito parent's sub-agent is incognito too: its chat used to be saved like
            // any other, keeping the delegated work after the parent chat was gone.
            val parentEphemeral = parentChatId
                ?.let { id -> runCatching { Uuid.parse(id) }.onFailure { me.rerere.rikkahub.data.ai.tools.logReadbackFailure(it) }.getOrNull() }
                ?.let { conversationRepo.getConversationById(it)?.isEphemeral }
                ?: false
            val runConversation = subAgentRunConversation(
                plan.childAssistantId,
                request,
                resolvedChatModelId,
                parentEphemeral,
                systemPrompt = plan.systemPrompt,
                memoryEnabled = plan.memoryEnabled,
            )
            conv = runConversation
            conversationRepo.insertConversation(runConversation)
            chatService.initializeConversation(runConversation.id)
            // Armed through the gate a resume uses: headless with no approval channel and only the
            // tools it may run unattended; its web grant (the agent's own, or the read-only web
            // tools the dispatching chat runs without asking, never beside his memory or a private
            // read); its max_trips; its tool scope (no `tools` list = the safe narrow default, not
            // the lead's full surface); its persona and per-run token cap. Disarmed in the finally.
            // Then the whole scope is checked before anything is sent.
            val webTools = SubAgentOverlay.webGrant(plan, inheritableWebTools(parentChatId))
            val childScope = SubAgentChildGate.Scope(
                runId,
                plan,
                webTools,
                // A shell reads his files like a private read: never beside web reads (B7 fix round).
                shellFrom = if (webTools.isEmpty()) helperShellFrom(parentChatId, plan, parentNotPresent) else null,
            )
            SubAgentChildGate.arm(runConversation.id, childScope)
            check(SubAgentChildGate.isArmed(runConversation.id, plan)) {
                "sub-agent chat ${runConversation.id} is not fully scoped; nothing was sent"
            }
            trackChild(runId, runConversation.id)
            // Held for the run so the live card can sample the chat; released in the finally.
            chatService.addConversationReference(runConversation.id)
            referenced = true
            liveSampler = startLiveSampler(runId, runConversation.id)

            // Prepend a wrap-up instruction. Some models naturally write a summary paragraph
            // after their tool-call sequence; others stop after the last tool result and emit
            // no closing text. Without explicit text the parent has nothing to harvest and
            // the sub-agent's findings are lost.
            val taskWithWrapup = buildString {
                append(effectiveTask)
                appendLine()
                appendLine()
                append("When you have finished, end with one short paragraph in plain text that summarises what you did and what you found. Do NOT stop on a tool call — finish with assistant text. The dispatcher harvests only your final text reply, so this paragraph is the entire response the parent sees.")
            }
            // Record the error-ring size before the run so only failures
            // from THIS run count as failure evidence below.
            val errorMark = chatService.errorCount()
            chatService.sendMessage(
                runConversation.id,
                listOf(UIMessagePart.Text(taskWithWrapup)),
                appOrigin = me.rerere.rikkahub.service.AppOrigin.SUB_AGENT,
            )
            // The naive form `withTimeoutOrNull { …first { it == null } }` followed by a
            // `finished == null` check is BROKEN: `.first { it == null }` returns the matched
            // value — which IS null on successful completion (the Job? went to null when the
            // LLM finished). So `finished == null` was true on BOTH timeout AND success, and
            // every sub-agent looked TIMED_OUT despite actually finishing. Use a Unit sentinel
            // so the two outcomes are distinguishable.
            // The declared timeout cannot outlive the child turn
            // budget it is waiting for; clamp it so the two caps agree.
            val waitTimeoutMs = TurnBudget.subAgentWaitMs(request.timeoutSeconds)
            val completed: Unit? = withTimeoutOrNull(waitTimeoutMs) {
                chatService.getGenerationJobStateFlow(runConversation.id).first { it == null }
                Unit
            }
            val timedOut = finishSubAgentWait(completed = completed != null) {
                runCatching { chatService.stopGeneration(runConversation.id) }
                    .onFailure { Log.w(TAG, "sub-agent timeout: stopGeneration failed for $runId", it) }
            }
            // Telemetry (audit I3): trip count + token totals from the child conversation.
            // Collected before the terminal branch so timeout/failure rows carry them too.
            stampChildUsage(runId, runConversation.id)
            if (timedOut) {
                markTerminal(
                    runId,
                    SubAgentStatus.TIMED_OUT,
                    "exceeded ${waitTimeoutMs / 1000}-second cap",
                )
                notifyParentIfBackground(parentChatId, registry.get(runId), parentNotPresent)
                return
            }
            // A user-stopped child turn is stamped
            // STOP_REASON_CANCELLED and completes from the session's perspective. Record the
            // sub-agent as CANCELLED, not SUCCEEDED with whatever partial text it produced.
            val childStopReason = cancellableCatching {
                conversationRepo.getConversationById(runConversation.id)
                    ?.messageNodes
                    ?.flatMap { it.messages }
                    ?.lastOrNull { it.role == MessageRole.ASSISTANT }
                    ?.stopReason
            }.onFailure { Log.w(TAG, "sub-agent stop-marker read failed for $runId", it) }
                .getOrNull()
            if (isCancelledTurn(childStopReason)) {
                markTerminal(runId, SubAgentStatus.CANCELLED, "child turn cancelled ($STOP_REASON_CANCELLED)")
                notifyParentIfBackground(parentChatId, registry.get(runId), parentNotPresent)
                return
            }
            // Harvest the assistant's final text from the conversation. Best-effort —
            // we read the latest persisted state of the conversation and concatenate any
            // text parts from the last assistant message. This mirrors how the
            // CronJobWorker treats LLM-mode jobs.
            val finalText = harvestFinalText(runConversation.id)
            // A failed generation completes normally from the session's
            // perspective; check the error ring so the run is not labelled SUCCEEDED with
            // an empty (or partial) result.
            val runFailure = chatService.terminalFailureFor(runConversation.id, errorMark)
            if (runFailure != null) {
                markTerminal(runId, SubAgentStatus.FAILED, runFailure)
                notifyParentIfBackground(parentChatId, registry.get(runId), parentNotPresent)
                return
            }
            registry.update(runId) {
                it.copy(
                    status = SubAgentStatus.SUCCEEDED,
                    result = finalText,
                    finishedAtMs = System.currentTimeMillis(),
                )
            }
            ledgerIds.remove(runId)?.let {
                agentRunRepo.markTerminal(it, AgentRunStatus.succeeded)
            }
            notifyParentIfBackground(parentChatId, registry.get(runId), parentNotPresent)
        } catch (t: Throwable) {
            Log.w(TAG, "sub-agent run failed", t)
            // CancellationException → CANCELLED, anything else → FAILED.
            val terminal = if (t is kotlinx.coroutines.CancellationException) SubAgentStatus.CANCELLED else SubAgentStatus.FAILED
            // Full-protocol round - tearing down only the supervisor coroutine left the
            // child conversation's generation running up to its turn budget (burning
            // tokens), and the finally-block unmark flipped its approval-gated calls to
            // interactive Pending - wedged invisibly behind a prompt nobody sees. The
            // timeout path already stops the child; the cancel/failure path did not.
            // The WHOLE cleanup runs under NonCancellable: a
            // cancelled job made every bare suspend call here (markTerminal,
            // notifyParentIfBackground) throw immediately, so the terminal bookkeeping
            // never landed and the run stayed "running" until boot recovery.
            withContext(NonCancellable) {
                conv?.let { c ->
                    stopChildGenerationOnCancel { chatService.stopGeneration(c.id) }
                    // A Stopped or crashed child spent tokens too; without the stamp the next
                    // budget refresh forgot them. Before markTerminal, which drops the ledger id.
                    stampChildUsage(runId, c.id)
                }
                markTerminal(runId, terminal, "${t::class.simpleName}: ${t.message.orEmpty()}")
                notifyParentIfBackground(parentChatId, registry.get(runId), parentNotPresent)
            }
            // Rethrow cancellation so structured concurrency
            // sees the supervisor die as cancelled, not completed.
            if (t is kotlinx.coroutines.CancellationException) throw t
        } finally {
            // The live collector and the chat reference go here, whatever happened: a leaked
            // one kept the child session (and the foreground service) alive.
            liveSampler?.cancel()
            conv?.let { runConversation ->
                SubAgentChildGate.disarm(runConversation.id)
                publishFinal(
                    runId,
                    if (referenced) chatService.getConversationFlow(runConversation.id).value.currentMessages else emptyList(),
                )
                if (referenced) chatService.removeConversationReference(runConversation.id)
            }
            if (conv == null) publishFinal(runId, emptyList())
            providerKeys.remove(runId)
            crewBooked.remove(runId)
            registry.clearJob(runId)
        }
    }

    /**
     * The child's trips and tokens onto the run, and its tokens and money (on a model paid per
     * token) into today's live tally and into its ledger row's metadata, so the daily budget sums
     * them on later dispatches. Best effort: a failed read or write only logs.
     */
    private suspend fun stampChildUsage(runId: String, childId: Uuid) {
        cancellableCatching {
            val child = conversationRepo.getConversationById(childId)
            if (child != null) {
                val selected = child.messageNodes.mapNotNull { node ->
                    node.messages.getOrNull(node.selectIndex)
                }
                val (trips, tokensIn, tokensOut) = childTelemetry(selected)
                registry.update(runId) {
                    it.copy(tripCount = trips, tokensIn = tokensIn, tokensOut = tokensOut)
                }
                val paidUsd = SubAgentBudget.paidUsd(selected, settingsStore.settingsFlow.value)
                // The final count joins today's live tally (the loop reported it per step).
                SubAgentBudget.live.report(childId.toString(), tokensIn + tokensOut, paidUsd)
                ledgerIds[runId]?.let { ledgerId ->
                    runCatching {
                        agentRunRepo.mergeMetadata(
                            ledgerId,
                            SubAgentBudget.metadataWithUsage(
                                existing = null,
                                inputTokens = tokensIn,
                                outputTokens = tokensOut,
                                costUsd = paidUsd,
                            ),
                        )
                    }.onFailure { Log.w(TAG, "budget metadata write failed for $runId", it) }
                }
                // A helper a crew chat started counts in that chat's daily spend.
                bookToCrew(runId, selected)
            }
        }.onFailure { Log.w(TAG, "telemetry collection failed for $runId", it) }
    }

    /** The child chat is known: on the run (the card opens it) and in its ledger row (recovery finds it). */
    private suspend fun trackChild(runId: String, childId: Uuid) {
        registry.update(runId) { it.copy(childConversationId = childId.toString()) }
        ledgerIds[runId]?.let { ledgerId -> agentRunRepo.mergeMetadata(ledgerId, SubAgentTeam.childMetadata(childId.toString())) }
    }

    private suspend fun markTerminal(runId: String, status: SubAgentStatus, error: String?) {
        registry.update(runId) {
            it.copy(
                status = status,
                error = error,
                finishedAtMs = System.currentTimeMillis(),
            )
        }
        // Phase 24 — mirror the terminal status into the cross-pillar ledger. TIMED_OUT and
        // FAILED both map to `failed`; CANCELLED maps to `cancelled`. (SUCCEEDED never
        // routes through here — it transitions the ledger row inline in executeRun.)
        ledgerIds.remove(runId)?.let { ledgerId ->
            val ledgerStatus = when (status) {
                SubAgentStatus.CANCELLED -> AgentRunStatus.cancelled
                SubAgentStatus.SUCCEEDED -> AgentRunStatus.succeeded
                else -> AgentRunStatus.failed
            }
            // The cancel path runs inside a cancelled coroutine; without
            // NonCancellable the suspend Room write was silently skipped (runCatching
            // swallows CancellationException), leaving the ledger row "running" until boot
            // recovery mislabelled a deliberate cancel as a crash.
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                agentRunRepo.markTerminal(ledgerId, ledgerStatus, error)
            }
        }
    }

    /**
     * Wake the parent conversation when a backgrounded sub-agent finishes — the parent's
     * LLM gets a synthetic user message describing the completion and naturally synthesises
     * a reply. Without this, the parent has no way to know the sub-agent finished except by
     * the user manually asking "what happened?".
     *
     * Skip rules:
     *  - Foreground runs: dispatch is synchronous (executionJob.join() in dispatch()), so the
     *    tool result already carries the final state. No wake needed.
     *  - Parents in headless mode: would loop / fork weirdly with cron + sub-agent + workflow
     *    runs. The parent must be a regular interactive (in-app or Telegram-bot) conversation.
     *  - parentChatId / runs missing: defensive.
     *  - Team members: a team posts ONE message when its join completes (postTeamJoin).
     *  - Runs Stop cancelled ([shouldNotifyParent]): the report would start a new turn about
     *    work he just stopped.
     *
     * Timing: ChatService.sendMessage queues behind a turn in flight (it no longer cancels
     * it). We still wait up to 5 minutes for the parent to be idle, so the result lands
     * after the reply the owner is reading, then post anyway rather than lose it.
     */
    private suspend fun notifyParentIfBackground(parentChatId: String?, run: SubAgentRun?, parentNotPresent: Boolean) {
        if (parentChatId == null || run == null || !shouldNotifyParent(run)) return
        val parentUuid = runCatching { Uuid.parse(parentChatId) }
            .onFailure { Log.w(TAG, "bad parent chat id $parentChatId", it) }
            .getOrNull() ?: return
        if (HeadlessConversations.isHeadless(parentUuid)) return

        // A TYPED completion part instead of a synthetic USER text.
        // The message still carries the user role (that is what makes the generation loop
        // resume), but the part type marks it as delegated-run provenance: the UI renders it
        // as a sub-agent chip and the model receives it as labelled external content (see
        // GenerationLoop.subAgentResultModelText), never as something the user typed.
        val part = UIMessagePart.SubAgentResult(
            runId = run.id,
            label = run.label,
            status = run.status.name,
            result = run.result?.takeIf { it.isNotBlank() && !run.noResult },
            error = run.error?.takeIf { it.isNotBlank() },
            requester = run.parentAssistantId.takeIf { it.isNotBlank() },
            metadata = SubAgentTeam.partMetadata(run, evidenceFor(run), run.agentId?.let { liveNameOf(run.id) }, System.currentTimeMillis()),
        )

        runCatching {
            withTimeoutOrNull(PARENT_IDLE_WAIT_MS) {
                chatService.getGenerationJobStateFlow(parentUuid).first { it == null }
                Unit
            }
            // He deleted the chat meanwhile: the result goes nowhere.
            if (!chatService.takesLateResults(parentUuid)) {
                Log.i(TAG, "run ${run.id}: parent $parentUuid is deleted; its result is dropped")
                return@runCatching
            }
            chatService.sendMessage(parentUuid, listOf(part), notPresent = parentNotPresent)
        }.onFailure {
            Log.w(TAG, "failed to notify parent $parentChatId of subagent completion", it)
        }
    }

    private suspend fun harvestFinalText(conversationId: Uuid): String {
        // The Conversation persisted by the generation pipeline contains the full message
        // history (messageNodes). Each MessageNode holds parallel branches in
        // `messages: List<UIMessage>` keyed by `selectIndex`. Walk the currently-selected
        // branch and pull text from the last assistant message — that's the sub-agent's
        // final summary.
        //
        // Robustness: if the last assistant message has NO Text part (some models stop
        // after a tool call and emit no closing text), walk back through previous assistant
        // messages and concatenate their Text parts so we don't return empty. Better to
        // surface partial intermediate text than to return "" and lose the sub-agent's
        // work entirely.
        return cancellableCatching {
            val conv = conversationRepo.getConversationById(conversationId) ?: return@cancellableCatching ""
            val selectedMessages = conv.messageNodes.mapNotNull { node ->
                node.messages.getOrNull(node.selectIndex)
            }
            val assistantMessages = selectedMessages.filter { msg ->
                msg.role.name.equals("assistant", ignoreCase = true)
            }
            if (assistantMessages.isEmpty()) return@cancellableCatching ""

            // Try the last assistant message's text first.
            val lastTexts = assistantMessages.last().parts
                .filterIsInstance<UIMessagePart.Text>()
                .joinToString("\n") { it.text }
                .trim()
            if (lastTexts.isNotBlank()) return@cancellableCatching lastTexts

            // Fallback: collect text from all assistant messages (preserve order).
            assistantMessages
                .flatMap { it.parts.filterIsInstance<UIMessagePart.Text>() }
                .joinToString("\n") { it.text }
                .trim()
        }.getOrDefault("")
    }
}

/**
 * Counts a child conversation's executed tool calls and sums per-message token usage —
 * the sub-agent telemetry fields encodeRun emits (trip_count / tokens_in / tokens_out)
 * that previously had no writer (audit I3). Pure so it is unit-testable without the
 * engine's dependency graph.
 */
internal fun childTelemetry(selectedMessages: List<UIMessage>): Triple<Int, Long, Long> {
    var trips = 0
    var tokensIn = 0L
    var tokensOut = 0L
    for (message in selectedMessages) {
        trips += message.getTools().count { it.isExecuted }
        message.usage?.let { usage ->
            tokensIn += usage.promptTokens.toLong()
            tokensOut += usage.completionTokens.toLong()
        }
    }
    return Triple(trips, tokensIn, tokensOut)
}

/**
 * The chat a sub-agent run works in; it inherits the parent chat's incognito flag. It runs as
 * [parentAssistant] (the lead, or the linked assistant of its agent). [systemPrompt] (the agent's
 * persona) and [memoryEnabled] (false = no memory) are stored on the chat itself, so its
 * transcript says who it was and a later read never runs it with the lead's memory.
 */
internal fun subAgentRunConversation(
    parentAssistant: Uuid,
    request: SubAgentRequest,
    chatModelId: Uuid?,
    parentEphemeral: Boolean,
    systemPrompt: String? = null,
    memoryEnabled: Boolean? = null,
): Conversation = Conversation.ofId(
    id = Uuid.random(),
    assistantId = parentAssistant,
    newConversation = true,
).copy(
    title = "[Sub-agent] ${request.label?.take(40) ?: request.task.take(40)}",
    chatModelId = chatModelId,
    isEphemeral = parentEphemeral,
    customSystemPrompt = systemPrompt?.takeIf { it.isNotBlank() },
    memoryEnabled = memoryEnabled,
)
