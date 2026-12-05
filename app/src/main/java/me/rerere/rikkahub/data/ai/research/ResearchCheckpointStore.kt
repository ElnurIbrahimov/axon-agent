package me.rerere.rikkahub.data.ai.research

import android.util.Log
import me.rerere.rikkahub.data.db.dao.ResearchCheckpointDao
import me.rerere.rikkahub.data.db.entity.ResearchCheckpointEntity
import me.rerere.rikkahub.utils.JsonInstant

/** A run's checkpoints in the database (one row per run). */
class ResearchCheckpointStore(private val dao: ResearchCheckpointDao) {

    fun sinkFor(runId: String) = ResearchCheckpointSink { checkpoint ->
        dao.upsert(
            ResearchCheckpointEntity(
                runId = runId,
                stateJson = JsonInstant.encodeToString(ResearchCheckpoint.serializer(), checkpoint),
                updatedAt = System.currentTimeMillis(),
            ),
        )
    }

    /** The run's last checkpoint; null when there is none or it no longer reads (another format). */
    suspend fun load(runId: String): ResearchCheckpoint? {
        val row = dao.get(runId) ?: return null
        return try {
            JsonInstant.decodeFromString(ResearchCheckpoint.serializer(), row.stateJson)
                .takeIf { it.format == ResearchCheckpoint.FORMAT }
        } catch (e: IllegalArgumentException) {
            Log.w("ResearchCheckpoint", "checkpoint of $runId unreadable; the run starts over", e)
            null
        }
    }

    suspend fun clear(runId: String) = dao.delete(runId)

    /** Drops checkpoints untouched for a week (their work is gone). */
    suspend fun sweep(nowMs: Long = System.currentTimeMillis()): Int = dao.sweep(nowMs - SWEEP_AFTER_MS)

    companion object {
        const val SWEEP_AFTER_MS = 7L * 24 * 60 * 60 * 1000
    }
}
