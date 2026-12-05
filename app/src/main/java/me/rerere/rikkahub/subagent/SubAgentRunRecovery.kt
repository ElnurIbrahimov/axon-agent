package me.rerere.rikkahub.subagent

import android.util.Log
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import me.rerere.rikkahub.data.agentrun.AgentRun
import me.rerere.rikkahub.data.agentrun.AgentRunKind
import me.rerere.rikkahub.data.agentrun.AgentRunRepository
import me.rerere.rikkahub.data.agentrun.AgentRunStatus
import me.rerere.rikkahub.utils.JsonInstant

private const val TAG = "SubAgentRunRecovery"

/**
 * Durable visibility for sub-agent runs.
 *
 * The registry is in-memory by design, but the unified AgentRun ledger already survives
 * process death: the boot recovery flips a stranded `queued`/`running` SubAgent row to
 * `process_lost` (with one aggregate notification) - and then nobody can tell WHICH parent
 * chat lost a sub-agent. This recovery reads the recent `process_lost` SubAgent rows after
 * the ledger sweep and re-inserts a terminal chip entry into [SubAgentRegistry], so every
 * affected parent conversation shows "sub-agent interrupted (process lost)" instead of the
 * run silently disappearing.
 *
 * Deliberately bounded: only rows updated within [MAX_AGE_MS] (24h), only rows not already
 * present in the registry, never a RUNNING entry (the process that owned it is gone).
 */
internal object SubAgentRunRecovery {

    const val MAX_AGE_MS = 24L * 60 * 60 * 1000
    private const val RECENT_LEDGER_ROWS = 200

    /** Pure filter, unit-testable without Room: which ledger rows deserve a recovery chip. */
    fun recoverable(runs: List<AgentRun>, nowMs: Long = System.currentTimeMillis()): List<AgentRun> =
        runs.filter { row ->
            row.kind == AgentRunKind.SubAgent.wire &&
                row.status == AgentRunStatus.process_lost.name &&
                nowMs - row.updatedAtMs <= MAX_AGE_MS
        }

    suspend fun recoverInto(
        registry: SubAgentRegistry,
        repo: AgentRunRepository,
        nowMs: Long = System.currentTimeMillis(),
    ): Int {
        val candidates = runCatching { repo.getRecent(RECENT_LEDGER_ROWS) }
            .onFailure { Log.w(TAG, "ledger read failed", it) }
            .getOrDefault(emptyList())
        var recovered = 0
        recoverable(candidates, nowMs).forEach { row ->
            if (registry.get(row.domainId) != null) return@forEach
            runCatching {
                registry.addPending(recoveredRun(row))
                recovered += 1
            }.onFailure { Log.w(TAG, "could not re-insert recovered run ${row.domainId}", it) }
        }
        return recovered
    }

    /**
     * The terminal entry a lost run comes back as: its chat, its team, its agent and the call that
     * started it come from the ledger row, so the team card shows "Interrupted" on the right row
     * and the transcript can still be opened. Never RUNNING, and nothing is re-sent: a child is
     * only ever resumed through [SubAgentChildGate].
     */
    internal fun recoveredRun(row: AgentRun): SubAgentRun {
        val metadata = runCatching { row.metadataJson?.takeIf { it.isNotBlank() }?.let { JsonInstant.parseToJsonElement(it).jsonObject } }
            .onFailure { me.rerere.common.android.Logging.log(TAG, "unreadable metadata on ${row.id}: ${it.message}") }
            .getOrNull()
        fun text(key: String): String? =
            (metadata?.get(key) as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        val label = text("label") ?: "Interrupted sub-agent"
        val assistantId = text("parent_assistant_id").orEmpty()
        val inBackground = (metadata?.get("run_in_background") as? JsonPrimitive)?.booleanOrNull ?: true
        return SubAgentRun(
            id = row.domainId,
            parentChatId = row.parentRunId,
            parentAssistantId = assistantId,
            label = label,
            task = "",
            modelId = null,
            tools = null,
            runInBackground = inBackground,
            timeoutSeconds = 0,
            maxTrips = 0,
            status = SubAgentStatus.CANCELLED,
            error = "process_lost: the app was killed before this sub-agent finished",
            startedAtMs = row.startedAtMs ?: row.createdAtMs,
            finishedAtMs = row.finishedAtMs ?: row.updatedAtMs,
            teamId = text("team_id"),
            agentId = text("agent_id"),
            childConversationId = text("child_conversation_id"),
            parentToolCallId = text("parent_tool_call_id"),
        )
    }
}
