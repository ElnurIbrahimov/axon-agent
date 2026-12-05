package me.rerere.rikkahub.data.db.dao

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import me.rerere.rikkahub.data.db.entity.MessageEmbeddingEntity

/**
 * SOTA round (v37) - derived cache for semantic message search (see [MessageEmbeddingEntity]).
 */
@Dao
interface MessageEmbeddingDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(rows: List<MessageEmbeddingEntity>)

    /** message_id -> text_hash for the whole cache; lets the writer skip unchanged rows. */
    /** Carries the model: the writer's skip key is model-aware. */
    @Query("SELECT message_id AS messageId, text_hash AS textHash, model AS model FROM MessageEmbeddingEntity")
    suspend fun hashesByMessageId(): List<MessageHashRow>

    @Query("SELECT * FROM MessageEmbeddingEntity WHERE message_id IN (:ids)")
    suspend fun byMessageIds(ids: List<String>): List<MessageEmbeddingEntity>

    /**
     * Full-protocol round - newest-first and hard-capped IN SQL. The service doc always
     * claimed the scan was capped in SQL; it was not, so every semantic search loaded and
     * decoded the whole 90-day window (tens of thousands of multi-KB blobs -> OOM/ANR on
     * large libraries). The model filter moved into SQL too, so the cap cannot be
     * consumed by rows from another embedding model.
     *
     * The window orders/filters on the MESSAGE's
     * timestamp. Schema v52 materializes that value into `effective_at`
     * (message_at ?: updated_at at write time; backfilled by Migration_51_52), so the
     * (model, effective_at) index serves filter + order without a scan.
     */
    @Query(
        // The window keys on the materialized effective_at column so
        // the (model, effective_at) index can serve both the filter and the ordering;
        // the old COALESCE predicate was unindexable and every search scanned + sorted
        // the whole cache.
        "SELECT * FROM MessageEmbeddingEntity WHERE effective_at >= :since AND model = :model " +
            // Incognito conversations never feed another surface: rows of
            // ephemeral conversations are invisible to the semantic serving scan even if
            // a legacy write slipped in before the index-write gate existed.
            "AND conversation_id NOT IN (SELECT id FROM conversationentity WHERE is_ephemeral = 1) " +
            "ORDER BY effective_at DESC LIMIT :limit"
    )
    suspend fun since(since: Long, model: String, limit: Int): List<MessageEmbeddingEntity>

    /**
     * The assistant scope belongs INSIDE the query, exactly as the FTS
     * arm does it. The service used to rank the global pool, keep 15, and then drop other
     * assistants' rows - so on a multi-assistant store a scoped search could come back with no
     * semantic contribution at all while strong matches sat at rank 16.
     */
    @Query(
        "SELECT * FROM MessageEmbeddingEntity WHERE effective_at >= :since AND model = :model " +
            "AND conversation_id NOT IN (SELECT id FROM conversationentity WHERE is_ephemeral = 1) " +
            "AND EXISTS (SELECT 1 FROM conversationentity c WHERE c.id = MessageEmbeddingEntity.conversation_id " +
            "AND c.assistant_id = :assistantId) " +
            "ORDER BY effective_at DESC LIMIT :limit"
    )
    suspend fun sinceForAssistant(
        since: Long,
        model: String,
        limit: Int,
        assistantId: String,
    ): List<MessageEmbeddingEntity>

    @Query("DELETE FROM MessageEmbeddingEntity WHERE conversation_id = :conversationId AND message_id NOT IN (:keepIds)")
    suspend fun deleteMissingForConversation(conversationId: String, keepIds: List<String>)

    /** SOTA round - conversation removal cleanup (embeddings are a derived cache). */
    @Query("DELETE FROM MessageEmbeddingEntity WHERE conversation_id = :conversationId")
    suspend fun deleteForConversation(conversationId: String)

    @Query("DELETE FROM MessageEmbeddingEntity")
    suspend fun deleteAll()

    @Query("SELECT COUNT(*) FROM MessageEmbeddingEntity")
    suspend fun count(): Int

    /** Ids present for one conversation (prune computes the delta itself). */
    @Query("SELECT message_id FROM MessageEmbeddingEntity WHERE conversation_id = :conversationId")
    suspend fun messageIdsForConversation(conversationId: String): List<String>

    /** Chunked delete by id (bind-variable-limit safe). */
    @Query("DELETE FROM MessageEmbeddingEntity WHERE message_id IN (:ids)")
    suspend fun deleteByMessageIds(ids: List<String>): Int

    /**
     * Age sweep for derived rows: anything that can no longer
     * be served by search must not accumulate forever. The predicate MIRRORS the serving
     * query (`COALESCE(message_at, updated_at)`): pre-v48 rows carry a NULL message_at and
     * were written off by the old `message_at IS NOT NULL` guard, living forever even though
     * their updated_at fell outside the window.
     */
    @Query(
        "DELETE FROM MessageEmbeddingEntity " +
            "WHERE COALESCE(message_at, updated_at) < :cutoff"
    )
    suspend fun deleteOlderThan(cutoff: Long): Int
}

data class MessageHashRow(
    @ColumnInfo("messageId") val messageId: String,
    @ColumnInfo("textHash") val textHash: String,
    @ColumnInfo("model") val model: String = "",
)
