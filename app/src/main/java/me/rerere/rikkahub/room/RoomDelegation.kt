package me.rerere.rikkahub.room

import me.rerere.rikkahub.data.db.entity.RoomTaskEntity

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
     * @param start receives the provisional run id and returns the engine's run id, or null when the
     *   run could not be started - in which case the claim is released and the task returns to the
     *   pool immediately instead of waiting for its lease to lapse.
     */
    suspend fun delegate(
        taskId: String,
        member: String,
        start: suspend (runId: String) -> String?,
    ): Boolean {
        val provisional = newRunId()
        // Two ways in, one rule: you may start a worker for work that is free, or for work you
        // already hold and have not delegated yet. Anything else - somebody else's claim, a closed
        // task - is refused before the worker is started.
        val claimed = store.claimForRun(taskId, member, provisional) ||
            attachToOwnClaim(taskId, member, provisional)
        if (!claimed) return false
        val engineRunId = runCatching { start(provisional) }.onFailure { error ->
            store.release(taskId)
            me.rerere.rikkahub.data.ai.tools.logReadbackFailure(error)
        }.getOrNull()
        // One release path for both failures: a throw was caught above, a null return falls here.
        if (engineRunId == null) {
            store.release(taskId)
            return false
        }
        if (engineRunId != provisional) store.attachRun(taskId, engineRunId)
        return true
    }

    /** True when [member] already holds [taskId] and no worker has been started for it yet. */
    private suspend fun attachToOwnClaim(taskId: String, member: String, runId: String): Boolean {
        val row = store.find(taskId) ?: return false
        if (row.status != RoomTaskEntity.Status.CLAIMED.wire) return false
        if (row.ownerMember != member) return false
        if (row.runId != null) return false
        return store.attachRun(taskId, runId)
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
}
