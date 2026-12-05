package me.rerere.rikkahub.ui.pages.runs

import androidx.lifecycle.ViewModel
import android.util.Log
import androidx.lifecycle.viewModelScope
import kotlin.uuid.Uuid
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.agentrun.AgentRun
import me.rerere.rikkahub.data.agentrun.AgentRunKind
import me.rerere.rikkahub.data.agentrun.AgentRunRepository
import me.rerere.rikkahub.data.repository.ScheduledJobRepository
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.CronJobScheduler
import me.rerere.rikkahub.subagent.SubAgentRegistry
import me.rerere.rikkahub.subagent.SubAgentRun

/**
 * Backs Settings → Agent activity: the cross-pillar `agent_runs` ledger (previously
 * write-only — five pillars wrote it, nothing read it) plus the actions that are honest
 * to offer: cancel a live run where a handle exists (sub-agent / research), re-fire a
 * cron job, open the related screen.
 */
private const val TAG = "RunsViewModel"

class RunsViewModel(
    private val agentRunRepository: AgentRunRepository,
    private val subAgentRegistry: SubAgentRegistry,
    private val scheduledJobRepository: ScheduledJobRepository,
    private val scheduler: CronJobScheduler,
    private val chatService: ChatService,
    // Workflow rows are cancellable through the engine's cooperative
    // abort channel.
    private val workflowEngine: me.rerere.rikkahub.workflow.execution.WorkflowEngine,
) : ViewModel() {

    /** Live board — queued / awaiting_approval / running rows, updating as they progress. */
    val inFlight: StateFlow<List<AgentRun>> = agentRunRepository.observeInFlight()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** Live sub-agent runs for per-row telemetry (trips / tokens), keyed by run id. */
    val subAgentRuns: StateFlow<Map<String, SubAgentRun>> = subAgentRegistry.runs

    private val _kindFilter = MutableStateFlow<AgentRunKind?>(null)
    val kindFilter: StateFlow<AgentRunKind?> = _kindFilter

    /** Terminal rows only — active runs live in the pinned section above. */
    val history: StateFlow<List<AgentRun>> =
        combine(agentRunRepository.observeRecent(200), _kindFilter) { runs, filter ->
            runs.filter { agentRunStatus(it).isTerminal }
                .filter { filter == null || agentRunKind(it) == filter }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun setKindFilter(kind: AgentRunKind?) {
        _kindFilter.value = kind
    }

    /**
     * Cancel a live run where a handle exists (sub-agents, research) - see canCancelRun.
     * [onStale] fires when the research row turned out finished/stale before the stop
     * .
     */
    fun cancelRun(run: AgentRun, onStale: () -> Unit = {}) {
        when (agentRunKind(run)) {
            AgentRunKind.SubAgent -> subAgentRegistry.requestCancel(run.domainId)
            AgentRunKind.Research -> {
                // The pipeline is cancellable by stopping the generation of the conversation
                // that owns it; the tool's catch-path records the run as cancelled.
                val conversationId = researchConversationId(run)
                    ?.let { id -> runCatching { Uuid.parse(id) }.getOrNull() }
                if (conversationId != null) {
                    viewModelScope.launch {
                        // Re-read the ledger row first and only stop while it is
                        // still non-terminal AND fresh. (No generation-id correlation exists
                        // in the data model yet; the freshness window is the honest proxy.)
                        val latest = runCatching { agentRunRepository.getById(run.id) }.getOrNull() ?: run
                        val stale = System.currentTimeMillis() - latest.updatedAtMs > 30 * 60 * 1000L
                        if (agentRunStatus(latest).isTerminal || stale) {
                            withContext(Dispatchers.Main) { onStale() }
                        } else {
                            runCatching { chatService.stopGeneration(conversationId) }
                        }
                    }
                }
            }
            AgentRunKind.Workflow -> {
                // The engine checks the abort flag at every step boundary
                // (cooperative stop; the row lands as ABORTED from its own completion path).
                workflowEngine.requestAbort(run.domainId)
            }
            AgentRunKind.Cron -> {
                // A running cron fire's worker is addressable by job id;
                // cancelling kills the fire, whose row heals to process_lost via the sweep.
                val jobId = cronJobId(run)
                if (jobId != null) {
                    viewModelScope.launch {
                        // Cancel used to drop the pending work and
                        // the alarm but leave the job enabled with a stale nextRunAtMs and
                        // nothing scheduled: the screen showed an ON job that would never fire
                        // again until a reboot or an edit. Cancelling a RUN must not cancel the
                        // SCHEDULE, so re-arm the next slot afterwards.
                        // A one-time job's run IS the job: once the user stops it, it is done.
                        // Disable it first, or the worker's cancel path (which keeps a once
                        // job's slot so a system stop can retry it) would fire it again.
                        runCatching { scheduledJobRepository.getById(jobId) }
                            .onFailure { Log.w(TAG, "cancelRun: read failed for $jobId", it) }
                            .getOrNull()
                            ?.takeIf { it.scheduleType == "once" && it.enabled }
                            ?.let { once ->
                                runCatching { scheduledJobRepository.update(once.copy(enabled = false, nextRunAtMs = null)) }
                                    .onFailure { Log.w(TAG, "cancelRun: disable failed for $jobId", it) }
                            }
                        runCatching { scheduler.cancel(jobId) }
                            .onFailure { Log.w(TAG, "cancelRun: cancel failed for $jobId", it) }
                        val job = runCatching { scheduledJobRepository.getById(jobId) }.onFailure { me.rerere.rikkahub.data.ai.tools.logReadbackFailure(it) }.getOrNull()
                        if (job != null && job.enabled) {
                            runCatching { scheduler.schedule(job) }
                                .onFailure { Log.w(TAG, "cancelRun: re-arm failed for $jobId", it) }
                        }
                    }
                }
            }
            else -> Unit
        }
    }

    /** Manual re-fire of a cron row's job — same path as the LLM's `trigger_job_now` tool. */
    fun rerunCron(run: AgentRun, onOutcome: (RerunOutcome) -> Unit) {
        val jobId = cronJobId(run)
        if (jobId == null) {
            onOutcome(RerunOutcome.NotFound)
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            val job = scheduledJobRepository.getById(jobId)
            val outcome = when {
                job == null -> RerunOutcome.NotFound
                !job.enabled -> RerunOutcome.Disabled
                else -> {
                    scheduler.triggerNow(jobId)
                    RerunOutcome.Fired
                }
            }
            withContext(Dispatchers.Main) { onOutcome(outcome) }
        }
    }

    enum class RerunOutcome { Fired, NotFound, Disabled }
}
