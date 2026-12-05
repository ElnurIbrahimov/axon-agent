package me.rerere.rikkahub.ui.pages.runs

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.agentrun.AgentRun
import me.rerere.rikkahub.data.agentrun.AgentRunKind
import me.rerere.rikkahub.data.agentrun.AgentRunStatus

/**
 * Pure helpers behind the Agent activity screen. Kept out of the composables so the
 * label / destination / eligibility logic is unit-testable.
 */

internal fun agentRunKind(run: AgentRun): AgentRunKind? = AgentRunKind.fromWire(run.kind)

internal fun agentRunStatus(run: AgentRun): AgentRunStatus = AgentRunStatus.fromName(run.status)

private fun agentRunMeta(run: AgentRun): Map<String, String> {
    val obj = runCatching {
        run.metadataJson?.let { Json.parseToJsonElement(it).jsonObject }
    }.getOrNull() ?: return emptyMap()
    // A nested value (a team's tool list) is skipped, not thrown on: the row still reads.
    return obj.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.contentOrNull?.let { k to it } }.toMap()
}

/** Best-effort human label: the name each writer put in metadata, else null (UI falls back). */
internal fun agentRunLabel(run: AgentRun): String? {
    val meta = agentRunMeta(run)
    return when (agentRunKind(run)) {
        AgentRunKind.SubAgent -> meta["label"]?.takeIf { it.isNotBlank() }
        AgentRunKind.Cron -> meta["job_name"]?.takeIf { it.isNotBlank() }
        AgentRunKind.Workflow -> meta["name"]?.takeIf { it.isNotBlank() }
        AgentRunKind.Telegram -> null
        AgentRunKind.ExternalAutomation -> meta["request_id"]?.takeIf { it.isNotBlank() }
        AgentRunKind.Research -> meta["question"]?.takeIf { it.isNotBlank() }
        null -> null
    }
}

/** Research round - live pipeline stage mirrored into metadata while a run is in flight. */
internal fun agentRunStage(run: AgentRun): String? =
    agentRunMeta(run)["stage"]?.takeIf { it.isNotBlank() }

/**
 * The chat a sub-agent run worked in (its read-only transcript), from the ledger metadata the
 * engine writes; null for other kinds and for rows written before the field existed.
 */
internal fun subAgentChildConversationId(run: AgentRun): String? =
    if (agentRunKind(run) == AgentRunKind.SubAgent) {
        agentRunMeta(run)["child_conversation_id"]?.takeIf { it.isNotBlank() }
    } else {
        null
    }

/**
 * Where tapping "Open" should go, derived from the kind + domain id. A sub-agent row opens the
 * work it did (its own chat); an older row without that link opens the chat that sent it.
 */
internal fun agentRunDestination(run: AgentRun): Screen? = when (agentRunKind(run)) {
    AgentRunKind.SubAgent -> (subAgentChildConversationId(run) ?: run.parentRunId)?.let { Screen.Chat(it) }
    AgentRunKind.Cron -> cronJobId(run)?.let { Screen.ScheduledJobDetail(it) }
    AgentRunKind.Workflow -> Screen.WorkflowDetail(run.domainId)
    AgentRunKind.Telegram -> Screen.Chat(run.domainId)
    AgentRunKind.ExternalAutomation ->
        agentRunMeta(run)["conversation_id"]?.let { Screen.Chat(it) }
    AgentRunKind.Research ->
        agentRunMeta(run)["conversation_id"]?.let { Screen.Chat(it) }
    null -> null
}

/** Cron rows key their domain id as `jobId:scheduledAtMs` (see CronJobWorker). */
internal fun cronJobId(run: AgentRun): String? =
    run.domainId.substringBefore(':').takeIf { it.isNotBlank() }

/** The conversation that owns a research run (null when absent - e.g. truncated metadata). */
internal fun researchConversationId(run: AgentRun): String? =
    if (agentRunKind(run) == AgentRunKind.Research) {
        agentRunMeta(run)["conversation_id"]?.takeIf { it.isNotBlank() }
    } else {
        null
    }

/**
 * Live cancel where a real handle exists: sub-agent rows (their registry holds the job)
 * and research rows (cancelled by stopping the owning conversation's generation). Cron /
 * workflow / telegram rows run inside workers that are not addressable per run, so they
 * honestly offer no cancel instead of a button that no-ops.
 */
internal fun canCancelRun(run: AgentRun): Boolean = when (agentRunKind(run)) {
    AgentRunKind.SubAgent -> !agentRunStatus(run).isTerminal
    AgentRunKind.Research -> !agentRunStatus(run).isTerminal && researchConversationId(run) != null
    // Workflows abort cooperatively; cron fires cancel by job id.
    AgentRunKind.Workflow -> !agentRunStatus(run).isTerminal
    AgentRunKind.Cron -> !agentRunStatus(run).isTerminal && cronJobId(run) != null
    else -> false
}

/**
 * improvement I5.1 - end bound for a row's elapsed label: the finish time when present; for
 * terminal rows that never recorded one (recovered / swept writers) the last update, so the
 * label freezes instead of counting forever; live rows stay open-ended (null = use now).
 */
internal fun elapsedEndMs(run: AgentRun): Long? =
    run.finishedAtMs ?: if (agentRunStatus(run).isTerminal) run.updatedAtMs else null

/** Re-run exists for cron rows only — via the scheduler's manual trigger. */
internal fun canRerunRun(run: AgentRun): Boolean =
    agentRunKind(run) == AgentRunKind.Cron && agentRunStatus(run).isTerminal

/** Compact duration label: "12s", "3m 4s", "1h 2m". */
internal fun elapsedLabel(startMs: Long, endMs: Long?, nowMs: Long = System.currentTimeMillis()): String {
    val totalSeconds = ((endMs ?: nowMs) - startMs).coerceAtLeast(0) / 1000
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    return when {
        hours > 0 -> "${hours}h ${minutes}m"
        minutes > 0 -> "${minutes}m ${seconds}s"
        else -> "${seconds}s"
    }
}

/**
 * Compact token count: "999", "12.3K", "1.2M". Locale-fixed so tests don't drift.
 * One decimal from 1K up: the old %.2fK below 10K rendered 9999 as
 * "10.00K" (precision swung at the boundary and read as ≥10K when it was not).
 */
internal fun formatTokenCount(value: Long): String = when {
    value >= 1_000_000 -> String.format(java.util.Locale.US, "%.1fM", value / 1_000_000.0)
    value >= 1_000 -> String.format(java.util.Locale.US, "%.1fK", value / 1_000.0)
    else -> value.toString()
}
