package me.rerere.rikkahub.data.forge

import me.rerere.rikkahub.data.agentrun.AgentRun

/**
 * Forge round - the deterministic half of the foundry: turn raw ledger rows into a digest
 * the drafting prompt can consume. Pure function, no IO, no LLM: every number in the
 * digest is directly verifiable against the input rows.
 *
 * Privacy: the digest is built ONLY from ledger fields (kind / status / times / bounded
 * error strings). Conversation content never enters the digest, and therefore never
 * reaches the drafting prompt.
 */
internal fun mineRuns(runs: List<AgentRun>, windowDays: Int = 30): MiningDigest {
    if (runs.isEmpty()) {
        return MiningDigest(
            windowDays = windowDays,
            runCount = 0,
            byKind = emptyMap(),
            byStatus = emptyMap(),
            failureClusters = emptyList(),
            recentFailures = emptyList(),
        )
    }

    val byKind = runs.groupingBy { it.kind }.eachCount()
    val byStatus = runs.groupingBy { it.status }.eachCount()

    // Failure clusters: bounded error signatures. Ledger errors are short codes/messages;
    // normalize to a stable label so variants of the same failure group together.
    // cancelled is deliberately excluded: a user decision is not a failure signature.
    val failedStatuses = setOf("failed", "process_lost")
    val failures = runs.filter { it.status in failedStatuses && !it.lastError.isNullOrBlank() }
    val clusters = failures
        .groupingBy { normalizeFailureLabel(it.lastError.orEmpty()) }
        .eachCount()
        .entries
        .sortedByDescending { it.value }
        .take(5)
        .map { FailureCluster(label = it.key, count = it.value) }
    val recentFailures = failures
        .sortedByDescending { it.createdAtMs }
        .take(10)
        .map { FailureSample(runId = it.id, kind = it.kind, error = it.lastError.orEmpty().take(200)) }

    // Slowest kind by average wall-clock of completed runs.
    val durationsByKind = runs
        .filter { it.startedAtMs != null && it.finishedAtMs != null && it.finishedAtMs >= it.startedAtMs }
        .groupBy { it.kind }
        .mapValues { (_, rows) -> rows.sumOf { (it.finishedAtMs!! - it.startedAtMs!!) }.toDouble() / rows.size }

    return MiningDigest(
        windowDays = windowDays,
        runCount = runs.size,
        byKind = byKind,
        byStatus = byStatus,
        failureClusters = clusters,
        recentFailures = recentFailures,
        slowestKind = durationsByKind.maxByOrNull { it.value }?.key,
        busiestKind = byKind.maxByOrNull { it.value }?.key,
    )
}

/**
 * Stable label for a failure signature: prefers the leading error code (text before the
 * first ':'), otherwise the first few words. Keeps clusters human-readable and bounded.
 */
internal fun normalizeFailureLabel(error: String): String {
    val trimmed = error.trim()
    if (trimmed.isEmpty()) return "unknown"
    val head = trimmed.substringBefore(':').trim()
    val base = if (head.length in 3..60) head else trimmed.take(60)
    return base.lowercase()
}
