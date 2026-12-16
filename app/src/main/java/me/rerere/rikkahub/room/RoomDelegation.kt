package me.rerere.rikkahub.room

import me.rerere.rikkahub.data.db.entity.RoomTaskEntity
import me.rerere.rikkahub.subagent.SubAgentRun
import me.rerere.rikkahub.subagent.SubAgentStatus

/**
 * Delegation that reaches a real worker and comes back.
 *
 * The board on its own only records intent: a `claimed` row says somebody took the work, not that
 * anything ran. This is the seam that makes the claim mean something - a claim names a worker run,
 * and the run's own outcome is what closes the task.
 *
 * Two orderings are deliberate and both are about the failure case:
 *
 *  - the CLAIM comes before the run starts. Starting first would let two members spawn two runs for
 *    one task, and the loser's run would keep burning tokens on work somebody else is doing.
 *  - a run that never starts RELEASES the claim. Otherwise a provider error or a rejected dispatch
 *    would park a task in `claimed` until a lease expired ten minutes later.
 *
 * The engine is passed in as a lambda rather than a dependency: the sub-agent engine already
 * depends on half the graph, and rooms must not become the edge that closes a cycle. It also makes
 * the ordering above testable without a provider.
 *
 * B7: the one way a row is handed to a helper (subagent_dispatch with task_id) and the one way
 * finished runs are written back (the round controller and the crew-task driver call [reconcile]
 * with [outcomeOf]). The old room-worker wiring around it is gone.
 */
class RoomDelegation(
    private val store: RoomTaskStore,
    private val newRunId: () -> String = { java.util.UUID.randomUUID().toString() },
) {

    /** What a run reports when it is finished. `null` from [reconcile]'s lookup means "still going". */
    data class Outcome(val ok: Boolean, val text: String?)

    /**
     * Claims [taskId] for a worker, starts it, and points the claim at the worker's own run id.
     *
     * @param leaseMs how long the claim holds: it must outlast the run, or the lease drops the run
     *   id and the run's result is refused.
     * @param start receives the provisional run id and returns the engine's run id, or null when the
     *   run could not be started - in which case the claim is released and the task returns to the
     *   pool immediately instead of waiting for its lease to lapse.
     */
    suspend fun delegate(
        taskId: String,
        member: String,
        leaseMs: Long = RoomTaskStore.LEASE_MS,
        start: suspend (runId: String) -> String?,
    ): Boolean {
        val provisional = newRunId()
        // Two ways in, one rule: you may start a worker for work that is free, or for work you
        // already hold and have not delegated yet. Anything else - somebody else's claim, a closed
        // task - is refused before the worker is started.
        val claimed = store.claimForRun(taskId, member, provisional, leaseMs) ||
            store.attachRunToOwnClaim(taskId, member, provisional, leaseMs)
        if (!claimed) return false
        val engineRunId = try {
            start(provisional)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            // Stopped while starting: the claim goes back, and the stop goes on (B7 fix round).
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { store.release(taskId) }
            throw cancelled
        } catch (error: Exception) {
            store.release(taskId)
            me.rerere.rikkahub.data.ai.tools.logReadbackFailure(error)
            null
        }
        // One release path for both failures: a throw was caught above, a null return falls here.
        if (engineRunId == null) {
            store.release(taskId)
            return false
        }
        if (engineRunId != provisional) store.attachRun(taskId, engineRunId)
        return true
    }

    /**
     * Writes every finished run's outcome back onto its task.
     *
     * A run that is still going (`lookup` returns null) is left alone; a run whose id no longer
     * matches the row is refused by [RoomTaskStore.settleRun], because the lease lapsed and the task
     * may already belong to somebody else. Returns how many tasks were settled.
     */
    suspend fun reconcile(
        lookup: suspend (runId: String) -> Outcome?,
    ): Int {
        var settled = 0
        store.withRun().forEach { task ->
            val runId = task.runId ?: return@forEach
            val outcome = runCatching { lookup(runId) }.onFailure { error ->
                me.rerere.rikkahub.data.ai.tools.logReadbackFailure(error)
            }.getOrNull() ?: return@forEach
            if (store.settleRun(task.id, runId, outcome.ok, outcome.text)) settled++
        }
        return settled
    }

    /** The tasks a caller should spawn work for: claimed by somebody, but with no run yet. */
    suspend fun awaitingWorker(conversationId: String): List<RoomTaskEntity> =
        store.read(conversationId).filter {
            it.status == RoomTaskEntity.Status.CLAIMED.wire && it.runId == null
        }

    companion object {
        /**
         * What a run's state writes back onto its row: nothing while it is pending or running, or
         * when the registry no longer knows it (a process death; the lease then frees the row);
         * done with its result once it succeeded; blocked with why for anything else (failed,
         * timed out, cancelled): work that still needs doing, never a silent pass.
         */
        fun outcomeOf(run: SubAgentRun?): Outcome? {
            run ?: return null
            return when (run.status) {
                SubAgentStatus.PENDING, SubAgentStatus.RUNNING -> null
                SubAgentStatus.SUCCEEDED -> Outcome(true, run.result.orEmpty())
                else -> Outcome(false, run.error ?: run.status.name.lowercase())
            }
        }
    }
}
