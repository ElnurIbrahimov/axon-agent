package me.rerere.rikkahub.room

import me.rerere.rikkahub.subagent.SubAgentEngine
import me.rerere.rikkahub.subagent.SubAgentRequest
import me.rerere.rikkahub.subagent.SubAgentRun
import me.rerere.rikkahub.subagent.SubAgentStatus

/**
 * The wiring that makes a board row run somewhere real.
 *
 * Kept as lambdas rather than engine dependencies: `SubAgentEngine` already depends on the chat
 * service, the settings store and half the tool graph, and rooms must not be the edge that closes a
 * DI cycle. It also means the two behaviours worth testing - which run id the claim adopts, and what
 * a terminal status writes back - are testable without a provider.
 *
 * Runs are dispatched in the BACKGROUND on purpose. The room round must not block on a worker: a
 * three-wake round has seconds of budget, and a sub-agent can take five minutes. The claim keeps the
 * task, the run id keeps the link, and the next round reconciles.
 */
class RoomWorkerWiring(
    private val store: RoomTaskStore,
    private val lookupRun: (runId: String) -> SubAgentRun?,
    private val dispatch: suspend (parentChatId: String, request: SubAgentRequest) -> SubAgentEngine.DispatchResult,
) {
    private val delegation = RoomDelegation(store)

    /**
     * Claims [taskId] for [memberId] and starts a background worker for it.
     *
     * The member id is the PARENT of the run, not the run's own identity: a sub-agent has no seat in
     * the room, so its work is attributed to the member that delegated it - the same attribution the
     * tool layer already guarantees.
     */
    suspend fun delegate(
        conversationId: String,
        memberId: String,
        taskId: String,
        title: String,
        detail: String?,
    ): Boolean = delegation.delegate(taskId, memberId) {
        val request = SubAgentRequest(
            task = listOfNotNull(title, detail?.takeIf { it.isNotBlank() }).joinToString("\n\n"),
            runInBackground = true,
            label = title.take(LABEL_MAX),
        )
        when (val result = dispatch(conversationId, request)) {
            is SubAgentEngine.DispatchResult.Ok -> result.run.id
            is SubAgentEngine.DispatchResult.Reject -> null
        }
    }

    /**
     * Writes finished runs back onto their tasks. Returns how many tasks were settled.
     *
     * A cancelled or timed-out run BLOCKS the task with the reason rather than failing it silently:
     * the member that owns it is the one who can decide whether to retry, split it or park it.
     */
    suspend fun reconcile(): Int = delegation.reconcile { runId ->
        val run = lookupRun(runId) ?: return@reconcile null
        when (run.status) {
            SubAgentStatus.PENDING, SubAgentStatus.RUNNING -> null
            SubAgentStatus.SUCCEEDED -> RoomDelegation.Outcome(true, run.result.orEmpty())
            else -> RoomDelegation.Outcome(false, run.error ?: run.status.name.lowercase())
        }
    }

    private companion object {
        /** A board label is a one-line title; anything longer belongs in the task detail. */
        const val LABEL_MAX = 80
    }
}
