package me.rerere.rikkahub.data.db.entity

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Wire-up round - one row per generate_video task. The remote provider works
 * asynchronously (create -> poll), so the task id + status live here and [VideoGenPollWorker]
 * drives them to a terminal state; the finished file lands in filesDir/videos and the
 * gallery row in `genmediaentity`.
 *
 * Status values: "pending" (created locally, submit in flight), "running" (provider
 * accepted), "succeeded", "failed".
 */
@Entity
data class VideoGenTaskEntity(
    @PrimaryKey
    val id: String,
    val provider: String,
    val taskId: String,
    val modelId: String,
    val prompt: String,
    val paramsJson: String,
    val status: String,
    val progress: Int? = null,
    val outputUrl: String? = null,
    val localPath: String? = null,
    val error: String? = null,
    val conversationId: String? = null,
    val createdAt: Long,
    val updatedAt: Long,
    val notified: Boolean = false,
) {
    companion object {
        const val STATUS_PENDING = "pending"
        const val STATUS_RUNNING = "running"
        const val STATUS_SUCCEEDED = "succeeded"
        const val STATUS_FAILED = "failed"
    }
}
