package me.rerere.rikkahub.data.db.dao

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import me.rerere.rikkahub.data.db.entity.ForecastEntity

/** v63 - hidden day forecasts and their scores. */
@Dao
interface ForecastDao {

    @Upsert
    suspend fun upsert(row: ForecastEntity)

    @Query("SELECT * FROM forecast WHERE id = :id")
    suspend fun get(id: String): ForecastEntity?

    @Query("SELECT * FROM forecast WHERE target_day = :targetDay ORDER BY made_at ASC")
    suspend fun forDay(targetDay: String): List<ForecastEntity>

    @Query("SELECT * FROM forecast WHERE status = :status ORDER BY target_day ASC")
    suspend fun byStatus(status: String): List<ForecastEntity>

    @Query("SELECT * FROM forecast ORDER BY made_at DESC")
    suspend fun all(): List<ForecastEntity>

    @Query("DELETE FROM forecast WHERE id = :id")
    suspend fun delete(id: String)

    /** Drops scored (or abstained, invalid) forecasts made before [cutoff]; open ones stay. Returns how many went. */
    @Query("DELETE FROM forecast WHERE status != 'open' AND made_at < :cutoff")
    suspend fun pruneBefore(cutoff: Long): Int
}
