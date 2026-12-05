package me.rerere.rikkahub.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow
import me.rerere.rikkahub.data.db.entity.ArtifactEntity

/**
 * Perf round - gallery projection row: everything the card renders, no content column.
 * [contentLength] comes from SQL `length(content)`, so the full feed stays light and the
 * document body only loads when a card is actually opened or shared.
 */
data class ArtifactSummary(
    val id: String,
    val title: String,
    val kind: String,
    val source: String,
    val pinned: Boolean,
    val version: Int,
    val createdAt: Long,
    val updatedAt: Long,
    val contentLength: Int,
)

@Dao
interface ArtifactDAO {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(artifact: ArtifactEntity)

    /** Batch re-insert used by the delete-undo path (restores a captured chain verbatim). */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(artifacts: List<ArtifactEntity>)

    /** Gallery order: pinned first, then most recently touched. */
    @Query("SELECT * FROM artifacts ORDER BY pinned DESC, updated_at DESC")
    fun listAll(): Flow<List<ArtifactEntity>>

    /** Gallery feed: only chain heads (rows no other revision points to as parent). */
    @Query(
        "SELECT * FROM artifacts " +
            "WHERE id NOT IN (SELECT parent_id FROM artifacts WHERE parent_id IS NOT NULL) " +
            "ORDER BY pinned DESC, updated_at DESC"
    )
    fun listHeads(): Flow<List<ArtifactEntity>>

    /** Perf round - gallery feed without the content column (size via SQL length()). */
    @Query(
        "SELECT id, title, kind, source, pinned, version, " +
            "created_at AS createdAt, updated_at AS updatedAt, length(content) AS contentLength " +
            "FROM artifacts " +
            "WHERE id NOT IN (SELECT parent_id FROM artifacts WHERE parent_id IS NOT NULL) " +
            "ORDER BY pinned DESC, updated_at DESC"
    )
    fun listHeadsSummaries(): Flow<List<ArtifactSummary>>

    /** Search arm - LIKE over title/kind/source; [query] must already be ESCAPE-escaped. */
    @Query(
        "SELECT id, title, kind, source, pinned, version, " +
            "created_at AS createdAt, updated_at AS updatedAt, length(content) AS contentLength " +
            "FROM artifacts " +
            "WHERE title LIKE '%' || :query || '%' ESCAPE '\\' " +
            "OR kind LIKE '%' || :query || '%' ESCAPE '\\' " +
            "OR source LIKE '%' || :query || '%' ESCAPE '\\' " +
            "ORDER BY updated_at DESC LIMIT :limit"
    )
    suspend fun searchSummaries(query: String, limit: Int): List<ArtifactSummary>

    /** True when no row references [id] as its parent (i.e. it is the latest revision). */
    @Query("SELECT NOT EXISTS(SELECT 1 FROM artifacts WHERE parent_id = :id)")
    suspend fun isHead(id: String): Boolean

    /**
     * The latest revision of the [chainKey]+[source] family, if one exists.
     * Keys on the stable chain_key (NOT the display title): a renamed artifact stays in
     * its family and the next save chains onto it instead of forking a new one.
     */
    @Query(
        "SELECT * FROM artifacts WHERE chain_key = :chainKey AND source = :source " +
            "AND id NOT IN (SELECT parent_id FROM artifacts WHERE parent_id IS NOT NULL) " +
            "ORDER BY created_at DESC LIMIT 1"
    )
    suspend fun findHeadByChainKey(chainKey: String, source: String): ArtifactEntity?

    /** SOTA plan 3.1 - artifacts created inside one conversation (study-session linkage). */
    @Query("SELECT * FROM artifacts WHERE conversation_id = :conversationId ORDER BY created_at DESC LIMIT :limit")
    fun listForConversation(conversationId: String, limit: Int): Flow<List<ArtifactEntity>>

    @Query("SELECT * FROM artifacts WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): ArtifactEntity?

    @Query("SELECT * FROM artifacts WHERE content_hash = :hash ORDER BY created_at DESC LIMIT 1")
    suspend fun getByHash(hash: String): ArtifactEntity?

    @Query("UPDATE artifacts SET pinned = :pinned, updated_at = :updatedAt WHERE id = :id")
    suspend fun setPinned(id: String, pinned: Boolean, updatedAt: Long): Int

    @Query("UPDATE artifacts SET title = :title, updated_at = :updatedAt WHERE id = :id")
    suspend fun rename(id: String, title: String, updatedAt: Long): Int

    @Query("DELETE FROM artifacts WHERE id = :id")
    suspend fun deleteById(id: String): Int

    /** D-9 program Phase 9 - artifacts saved in [startMs, endMs) for the recap. */
    @Query("SELECT COUNT(*) FROM artifacts WHERE created_at >= :startMs AND created_at < :endMs")
    suspend fun countCreatedBetween(startMs: Long, endMs: Long): Int

    /** Purge a deleted chat's derived rows. */
    @Query("DELETE FROM artifacts WHERE conversation_id = :conversationId")
    suspend fun deleteForConversation(conversationId: String)
}
