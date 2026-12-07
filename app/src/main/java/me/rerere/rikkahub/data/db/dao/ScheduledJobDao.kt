package me.rerere.rikkahub.data.db.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow
import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity

@Dao
interface ScheduledJobDao {
    @Query("SELECT * FROM scheduled_jobs ORDER BY createdAtMs DESC")
    suspend fun getAll(): List<ScheduledJobEntity>

    @Query("SELECT * FROM scheduled_jobs ORDER BY createdAtMs DESC")
    fun observeAll(): Flow<List<ScheduledJobEntity>>

    @Query("SELECT * FROM scheduled_jobs WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): ScheduledJobEntity?

    /** Live [getById] for the job screen: null while no job has [id] (never stored, or deleted). */
    @Query("SELECT * FROM scheduled_jobs WHERE id = :id LIMIT 1")
    fun observeById(id: String): Flow<ScheduledJobEntity?>

    @Query("SELECT * FROM scheduled_jobs WHERE enabled = 1")
    suspend fun getEnabled(): List<ScheduledJobEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(job: ScheduledJobEntity)

    @Update
    suspend fun update(job: ScheduledJobEntity)

    /**
     * Apply a finished run's OWNER-scoped fields only. The worker holds a
     * snapshot taken when the run started, minutes earlier, so a full-row @Update reverted any
     * edit the user made in between (disable, rename, new prompt, new schedule). Only the
     * columns a run actually owns are written here, and `enabled` can only be turned OFF: the
     * CASE preserves the live value otherwise, so a disable that landed mid-run wins.
     */
    @Query(
        "UPDATE scheduled_jobs SET " +
            "lastRunAtMs = :lastRunAtMs, " +
            "runsSoFar = :runsSoFar, " +
            "enabled = CASE WHEN :disable = 1 THEN 0 ELSE enabled END, " +
            "nextRunAtMs = CASE WHEN :disable = 1 OR enabled = 0 THEN NULL ELSE nextRunAtMs END " +
            "WHERE id = :id",
    )
    suspend fun applyRunOutcome(
        id: String,
        lastRunAtMs: Long,
        runsSoFar: Int,
        disable: Boolean,
    )

    /** Column-scoped re-arm: never rewrites the user-editable fields. */
    @Query("UPDATE scheduled_jobs SET nextRunAtMs = :nextRunAtMs WHERE id = :id")
    suspend fun setNextRunAtMs(id: String, nextRunAtMs: Long?)

    /**
     * Column-scoped on/off switch. A whole-row write from a row read a moment earlier reverted the
     * last-run time and count a run that finished in between had just written.
     */
    @Query("UPDATE scheduled_jobs SET enabled = :enabled WHERE id = :id")
    suspend fun setEnabled(id: String, enabled: Boolean)

    @Delete
    suspend fun delete(job: ScheduledJobEntity)

    @Query("DELETE FROM scheduled_jobs WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query(
        "SELECT * FROM scheduled_jobs WHERE " +
            "name LIKE '%' || :q || '%' ESCAPE '\\' OR " +
            "prompt LIKE '%' || :q || '%' ESCAPE '\\' OR " +
            "COALESCE(description,'') LIKE '%' || :q || '%' ESCAPE '\\' OR " +
            "COALESCE(tags,'') LIKE '%' || :q || '%' ESCAPE '\\' " +
            "ORDER BY createdAtMs DESC LIMIT :limit"
    )
    suspend fun search(q: String, limit: Int): List<ScheduledJobEntity>

    @Query("SELECT * FROM scheduled_jobs WHERE " +
           "(:tag IS NULL OR (',' || COALESCE(tags,'') || ',') LIKE '%,' || :tag || ',%' ESCAPE '\\') AND " +
           "(:mode IS NULL OR mode = :mode) AND " +
           "(:enabledOrNull IS NULL OR enabled = :enabledOrNull) " +
           "ORDER BY createdAtMs DESC")
    suspend fun listFiltered(tag: String?, mode: String?, enabledOrNull: Boolean?): List<ScheduledJobEntity>
}
