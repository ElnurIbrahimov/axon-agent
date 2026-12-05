package me.rerere.rikkahub.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow
import me.rerere.rikkahub.data.db.entity.HerProjectEntity
import me.rerere.rikkahub.data.db.entity.HerProjectLogEntity
import me.rerere.rikkahub.data.db.entity.HerSessionEntity

/**
 * Her Own Life - The Study (v42): projects, their logs, and session records.
 * Kept lean; all business rules live in HerStudyStore.
 */
@Dao
interface HerStudyDAO {
    // ---- projects ----

    @Query("SELECT * FROM her_project ORDER BY updated_at DESC")
    fun allProjectsFlow(): Flow<List<HerProjectEntity>>

    @Query("SELECT * FROM her_project WHERE status = 'active' ORDER BY updated_at DESC LIMIT 1")
    suspend fun activeProject(): HerProjectEntity?

    @Query("SELECT * FROM her_project WHERE status = 'active' ORDER BY updated_at DESC LIMIT 1")
    fun activeProjectFlow(): Flow<HerProjectEntity?>

    @Query("SELECT * FROM her_project WHERE status = 'proposed' ORDER BY created_at DESC LIMIT 1")
    fun proposedProjectFlow(): Flow<HerProjectEntity?>

    @Query("SELECT * FROM her_project WHERE id = :id")
    suspend fun projectById(id: String): HerProjectEntity?

    @Query("SELECT * FROM her_project WHERE id = :id")
    fun projectFlow(id: String): Flow<HerProjectEntity?>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertProject(project: HerProjectEntity)

    @Update
    suspend fun updateProject(project: HerProjectEntity)

    // ---- log ----

    @Query("SELECT * FROM her_project_log WHERE project_id = :projectId ORDER BY created_at ASC, id ASC")
    fun logFlow(projectId: String): Flow<List<HerProjectLogEntity>>

    // Prefix existence check for the weekly letter: the old dedupe scanned only
    // the last 60 log entries, so a busy week pushed the letter marker out of the window and
    // the letter re-wrote + re-notified. substr() instead of LIKE - no metacharacter risk.
    @Query(
        "SELECT COUNT(*) FROM her_project_log WHERE project_id = :projectId AND " +
            "entry_type = 'summary' AND substr(content, 1, length(:prefix)) = :prefix"
    )
    suspend fun countSummaryWithPrefix(projectId: String, prefix: String): Int

    // Range read for the weekly letter's context: a limit-60 window could drop
    // early-week entries on a busy week (and then the letter described the wrong week).
    @Query(
        "SELECT * FROM her_project_log WHERE project_id = :projectId AND " +
            "created_at >= :fromMs AND created_at < :toMs ORDER BY created_at DESC, id DESC"
    )
    suspend fun logBetween(projectId: String, fromMs: Long, toMs: Long): List<HerProjectLogEntity>

    @Query("SELECT * FROM her_project_log WHERE project_id = :projectId ORDER BY created_at DESC, id DESC LIMIT :limit")
    suspend fun recentLog(projectId: String, limit: Int): List<HerProjectLogEntity>

    /** SOTA plan 1.1 - timeline substrate: recent study log entries across projects. */
    @Query("SELECT * FROM her_project_log ORDER BY created_at DESC, id DESC LIMIT :limit")
    suspend fun recentLogAll(limit: Int): List<HerProjectLogEntity>

    @Query("SELECT * FROM her_project_log WHERE entry_type = 'showing' ORDER BY created_at DESC, id DESC LIMIT 1")
    fun latestShowingFlow(): Flow<HerProjectLogEntity?>

    @Insert
    suspend fun insertLogEntries(entries: List<HerProjectLogEntity>)

    // ---- sessions ----

    @Query("SELECT * FROM her_session WHERE project_id = :projectId ORDER BY started_at DESC")
    fun sessionsFlow(projectId: String): Flow<List<HerSessionEntity>>

    // Quota counts CONSUMED sessions: failed/timed-out runs (outcome='failed')
    // returned no value and must not eat the week (a provider outage used to do exactly that).
    // 'advanced'/'stalled'/in-flight rows count.
    @Query("SELECT COUNT(*) FROM her_session WHERE started_at >= :sinceMs AND (outcome IS NULL OR outcome <> 'failed')")
    fun countSessionsSinceFlow(sinceMs: Long): Flow<Int>

    @Query("SELECT COUNT(*) FROM her_project_log WHERE project_id = :projectId AND entry_type = 'session_start'")
    suspend fun countSessionStarts(projectId: String): Int

    /**
     * Session-start bookends since [sinceMs], across all projects.
     *
     * The weekly quota used to read finished `her_session` rows, but those are written in the
     * terminal finally: a session killed mid-run (process death, reboot, force-stop) left no row,
     * so it cost nothing and the owner got unlimited extra sessions that week. The bookend is
     * written when the session BEGINS, so it survives the crash.
     */
    @Query("SELECT COUNT(*) FROM her_project_log WHERE entry_type = 'session_start' AND created_at >= :sinceMs")
    suspend fun countSessionStartsSince(sinceMs: Long): Int

    // See countSessionsSinceFlow.
    @Query("SELECT COUNT(*) FROM her_session WHERE started_at >= :sinceMs AND (outcome IS NULL OR outcome <> 'failed')")
    suspend fun countSessionsSince(sinceMs: Long): Int

    /** SOTA plan 3.3 - sessions of one project in a half-open window (weekly letter). */
    @Query("SELECT COUNT(*) FROM her_session WHERE project_id = :projectId AND started_at >= :fromMs AND started_at < :toMs")
    suspend fun countSessionsBetween(projectId: String, fromMs: Long, toMs: Long): Int

    @Insert
    suspend fun insertSession(session: HerSessionEntity)

    /** D-9 program Phase 9 - study log entries written in [startMs, endMs) for the recap. */
    @Query("SELECT COUNT(*) FROM her_project_log WHERE created_at >= :startMs AND created_at < :endMs")
    suspend fun countEntriesBetween(startMs: Long, endMs: Long): Int

    /** A project outlives a deleted conversation; only the link goes. */
    @Query("UPDATE her_project SET conversation_id = NULL WHERE conversation_id = :conversationId")
    suspend fun clearConversation(conversationId: String)
}
