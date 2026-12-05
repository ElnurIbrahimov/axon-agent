package me.rerere.rikkahub.data.db.entity

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Deep-research round — one row per `deep_research` tool run. The engine writes the live row
 * (status running) before fan-out and rewrites it at each terminal branch, so the report
 * survives process death and the chat card can re-open it by run id.
 *
 * Status values: "planned" (a deep run's plan waits for the user to start it), "running"
 * (in flight), "succeeded", "partial" (budget hit, gathered sources returned), "failed".
 */
@Entity
data class ResearchRunEntity(
    @PrimaryKey
    val id: String,
    val question: String,
    val status: String,
    val reportMd: String? = null,
    val sourcesJson: String? = null,
    val conversationId: String? = null,
    val runId: String? = null,
    val error: String? = null,
    /** Research round (v36): last pipeline stage, for live progress + post-mortems. */
    val stage: String? = null,
    val createdAt: Long,
    val updatedAt: Long,
) {
    companion object {
        const val STATUS_PLANNED = "planned"
        const val STATUS_RUNNING = "running"
        const val STATUS_SUCCEEDED = "succeeded"
        const val STATUS_PARTIAL = "partial"
        const val STATUS_FAILED = "failed"
    }
}
