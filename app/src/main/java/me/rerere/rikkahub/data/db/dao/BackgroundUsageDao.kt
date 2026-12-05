package me.rerere.rikkahub.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow
import me.rerere.rikkahub.data.db.entity.BackgroundUsageEntity

@Dao
abstract class BackgroundUsageDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    protected abstract suspend fun insertIgnore(row: BackgroundUsageEntity): Long

    @Query(
        "UPDATE background_usage SET calls = calls + :calls, prompt_tokens = prompt_tokens + :prompt, " +
            "completion_tokens = completion_tokens + :completion, cached_tokens = cached_tokens + :cached, " +
            "cache_write_tokens = cache_write_tokens + :cacheWrite, reported_cost_usd = reported_cost_usd + :cost " +
            "WHERE day = :day AND source = :source AND conversation_id = :conversationId AND model_id = :modelId",
    )
    protected abstract suspend fun addTo(
        day: String,
        source: String,
        conversationId: String,
        modelId: String,
        calls: Int,
        prompt: Int,
        completion: Int,
        cached: Int,
        cacheWrite: Int,
        cost: Double,
    )

    /** Adds [row] to its day/kind/chat/model total (a new row the first time). */
    @Transaction
    open suspend fun add(row: BackgroundUsageEntity) {
        if (insertIgnore(row) != -1L) return
        addTo(
            row.day, row.source, row.conversationId, row.modelId, row.calls, row.promptTokens,
            row.completionTokens, row.cachedTokens, row.cacheWriteTokens, row.reportedCostUsd,
        )
    }

    @Query("SELECT * FROM background_usage")
    abstract suspend fun all(): List<BackgroundUsageEntity>

    @Query("SELECT * FROM background_usage")
    abstract fun observeAll(): Flow<List<BackgroundUsageEntity>>
}
