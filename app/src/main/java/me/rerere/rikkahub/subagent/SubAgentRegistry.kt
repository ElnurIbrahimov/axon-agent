package me.rerere.rikkahub.subagent

import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.ConcurrentHashMap

/**
 * Phase 11 — in-memory store of sub-agent runs + their associated coroutine [Job]s.
 *
 * The map of runs is a [StateFlow] so the chat UI's chip row can collect it; the map of
 * jobs is private since callers shouldn't be cancelling Jobs through random handles.
 * Capped at [SubAgentDefaults.REGISTRY_LRU_CAP] entries — when the cap is reached, the
 * oldest TERMINAL run gets evicted (running runs are never evicted).
 *
 * The registry intentionally does NOT enforce concurrency caps on its own — that's the
 * engine's job, since the engine has access to per-assistant configuration. This object
 * is just a typed mutable map with cancel hooks.
 */
class SubAgentRegistry {

    private val _runs = MutableStateFlow<Map<String, SubAgentRun>>(emptyMap())
    val runs: StateFlow<Map<String, SubAgentRun>> = _runs

    /**
     * Side-table of cancellable Jobs for currently RUNNING runs. Removed once the run
     * reaches a terminal status. Kept separate from the StateFlow because [Job] is not
     * serialisable and we don't want UI consumers re-collecting on Job-pointer churn.
     */
    private val activeJobs: ConcurrentHashMap<String, Job> = ConcurrentHashMap()

    /**
     * Team members waiting for a free slot: listed (PENDING, cancellable) but not yet holding a
     * slot, so they do not count against the caps until [admit].
     */
    private val queued: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun addPending(run: SubAgentRun, job: Job? = null) {
        _runs.update { current ->
            val pruned = pruneIfNeeded(current)
            pruned + (run.id to run)
        }
        if (job != null) activeJobs[run.id] = job
    }

    /** List [run] as waiting its turn: visible and cancellable, not counted against the caps. */
    fun addQueued(run: SubAgentRun) {
        queued.add(run.id)
        addPending(run)
    }

    /** The run leaves the queue (it got a slot, or it ended before getting one). */
    fun admit(id: String) {
        queued.remove(id)
    }

    fun isQueued(id: String): Boolean = id in queued

    /** Runs holding a slot: pending or running, and not waiting in a team's queue. */
    fun activeRuns(): List<SubAgentRun> = _runs.value.values.filter { it.holdsSlot() }

    /** One team's runs, in start order. */
    fun runsOfTeam(teamId: String): List<SubAgentRun> =
        _runs.value.values.filter { it.teamId == teamId }.sortedBy { it.startedAtMs }

    /** How many of one team's runs have not ended yet (queued ones included). */
    fun activeInTeam(teamId: String): Int =
        _runs.value.values.count {
            it.teamId == teamId && (it.status == SubAgentStatus.RUNNING || it.status == SubAgentStatus.PENDING)
        }

    private fun SubAgentRun.holdsSlot(): Boolean =
        (status == SubAgentStatus.RUNNING || status == SubAgentStatus.PENDING) && id !in queued

    fun update(id: String, transform: (SubAgentRun) -> SubAgentRun) {
        _runs.update { current ->
            val existing = current[id] ?: return@update current
            current + (id to transform(existing))
        }
    }

    fun setJob(id: String, job: Job) {
        activeJobs[id] = job
    }

    fun get(id: String): SubAgentRun? = _runs.value[id]

    fun list(activeOnly: Boolean): List<SubAgentRun> {
        val all = _runs.value.values
        return if (activeOnly) all.filter { it.status == SubAgentStatus.RUNNING || it.status == SubAgentStatus.PENDING }
        else all.toList()
    }

    fun activeCountForAssistant(parentAssistantId: String): Int =
        _runs.value.values.count { it.parentAssistantId == parentAssistantId && it.holdsSlot() }

    fun globalActiveCount(): Int = _runs.value.values.count { it.holdsSlot() }

    /**
     * Cancel a single run by id. Returns true if a cancellable job existed; false if the
     * run was already in a terminal state or if the id is unknown. Marking the status to
     * CANCELLED is the caller's job (typically the engine after the Job's onCompletion
     * fires) so we don't double-write.
     */
    fun requestCancel(id: String): Boolean {
        val job = activeJobs.remove(id) ?: return false
        job.cancel()
        return true
    }

    /**
     * Cancel every currently-active run dispatched from [parentChatId]. Hooked into the
     * Telegram /stop handler and the in-app stop button so a single tick takes down the
     * parent generation AND all of its sub-agents. Only those started before
     * [startedBeforeMs] when given: a Telegram /stop in a backlog stops the helpers of what
     * came before it, not those of the message after it that already runs. And only those started
     * at or after [startedFromMs] when given: a turn's own helpers, not those started before it or
     * after it ended. Returns the count cancelled.
     */
    fun cancelAllForParent(parentChatId: String, startedBeforeMs: Long = Long.MAX_VALUE, startedFromMs: Long = Long.MIN_VALUE): Int {
        var count = 0
        val toCancel = _runs.value.values
            .filter { it.parentChatId == parentChatId && (it.status == SubAgentStatus.RUNNING || it.status == SubAgentStatus.PENDING) }
            .filter { it.startedAtMs < startedBeforeMs }
            .filter { it.startedAtMs >= startedFromMs }
            .map { it.id }
        for (runId in toCancel) {
            if (requestCancel(runId)) count++
        }
        return count
    }

    fun clearJob(id: String) {
        activeJobs.remove(id)
    }

    private fun pruneIfNeeded(current: Map<String, SubAgentRun>): Map<String, SubAgentRun> {
        if (current.size < SubAgentDefaults.REGISTRY_LRU_CAP) return current
        // Evict the oldest TERMINAL run; never evict a running one. If every run is
        // running, the cap would be exceeded — we accept this since it should be rare
        // (50 concurrent sub-agents would already have been blocked by the global cap of 30).
        val terminalSorted = current.values
            .filter { it.status != SubAgentStatus.RUNNING && it.status != SubAgentStatus.PENDING }
            .sortedBy { it.finishedAtMs ?: it.startedAtMs }
        val toEvictId = terminalSorted.firstOrNull()?.id
        return if (toEvictId != null) current - toEvictId else current
    }
}
