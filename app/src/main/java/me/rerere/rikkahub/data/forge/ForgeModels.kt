package me.rerere.rikkahub.data.forge

import kotlinx.serialization.Serializable

/**
 * Forge round (New Rika Research B4) - the skill foundry's data shapes.
 *
 * Forge is PROPOSE-ONLY: it mines the run ledger, drafts one skill, tests it in a headless
 * conversation, and stages it for review. Nothing reaches the live skills directory until
 * the user approves it from the Skills page.
 */
@Serializable
data class ForgeProposal(
    val id: String,
    val createdAtMs: Long,
    val title: String,
    /** Slug to install under; validated `[a-z0-9][a-z0-9-]{2,40}` and collision-free. */
    val skillName: String,
    val description: String,
    val rationale: String,
    val evidenceRunIds: List<String> = emptyList(),
    /** Human-readable summary of what the miner saw (counts, clusters). */
    val digestSummary: String = "",
    val modelId: String = "",
    val testPassed: Boolean? = null,
    val testNotes: String = "",
    val status: String = STATUS_PENDING,
    /** Phase 2: a new skill, or a better version of an installed one; or a skill from a habit ([KIND_HABIT]). */
    val kind: String = KIND_NEW,
    /** The proposed version's results on its suite. */
    val scorecard: Scorecard? = null,
    /** For an improvement: the installed version's results on the same suite. */
    val baseline: Scorecard? = null,
    /** Tool calls the skill would have saved; orders the queue. */
    val priority: Int = 0,
    /** The tool sequence it was mined from, so the same procedure is not proposed twice. */
    val signature: List<String> = emptyList(),
    val version: Int = 1,
) {
    companion object {
        const val STATUS_PENDING = "pending"
        const val STATUS_APPROVED = "approved"
        const val STATUS_REJECTED = "rejected"
        const val KIND_NEW = "new"
        const val KIND_IMPROVE = "improve"

        /** A habit Axon is sure of, staged by HabitPromotion; installed like a new skill, only if he approves. */
        const val KIND_HABIT = "habit"
    }
}

/** One clustered failure signature from the ledger. */
@Serializable
data class FailureCluster(
    val label: String,
    val count: Int,
)

/** A concrete failing run the drafter may cite as evidence. */
@Serializable
data class FailureSample(
    val runId: String,
    val kind: String,
    val error: String,
)

/**
 * What the miner hands the drafter. Ledger-only by construction: counts, statuses, short
 * error strings - never conversation content.
 */
@Serializable
data class MiningDigest(
    val windowDays: Int,
    val runCount: Int,
    val byKind: Map<String, Int>,
    val byStatus: Map<String, Int>,
    val failureClusters: List<FailureCluster>,
    val recentFailures: List<FailureSample>,
    val slowestKind: String? = null,
    val busiestKind: String? = null,
) {
    fun summary(): String = buildString {
        append("runs=$runCount over ${windowDays}d")
        if (byKind.isNotEmpty()) {
            append("; kinds=")
            append(byKind.entries.sortedByDescending { it.value }.joinToString(",") { "${it.key}:${it.value}" })
        }
        if (byStatus.isNotEmpty()) {
            append("; status=")
            append(byStatus.entries.sortedByDescending { it.value }.joinToString(",") { "${it.key}:${it.value}" })
        }
        if (failureClusters.isNotEmpty()) {
            append("; top_failures=")
            append(failureClusters.joinToString(" | ") { "${it.label} x${it.count}" })
        }
    }
}
