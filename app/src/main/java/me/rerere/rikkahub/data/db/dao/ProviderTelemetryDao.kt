package me.rerere.rikkahub.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import me.rerere.rikkahub.data.db.entity.ProviderTelemetryEntity

/**
 * SOTA round (v37) - local-only latency samples (see [ProviderTelemetryEntity]).
 *
 * Full-protocol round - doc correction: pruning is the 90-day DELETE in
 * ProviderTelemetryStore, not DatabaseMaintenance, and the table lives inside
 * rikka_hub.db, so it rides every whole-database backup snapshot. Content is
 * durations + status classes only, but the "never backed up" claim was wrong.
 */
@Dao
interface ProviderTelemetryDao {

    @Insert
    suspend fun insert(row: ProviderTelemetryEntity)

    @Insert
    suspend fun insertAll(rows: List<ProviderTelemetryEntity>)

    @Query("SELECT * FROM ProviderTelemetryEntity WHERE ts >= :since ORDER BY ts DESC LIMIT :limit")
    suspend fun since(since: Long, limit: Int = 5000): List<ProviderTelemetryEntity>

    @Query("DELETE FROM ProviderTelemetryEntity WHERE ts < :cutoff")
    suspend fun deleteOlderThan(cutoff: Long): Int
}
