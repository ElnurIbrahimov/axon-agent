package me.rerere.rikkahub.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * SOTA round (v37) - cached message embeddings for semantic message search.
 *
 * Derived data: regenerable at any time from `message_node`, populated lazily
 * (embed-on-write + one bounded boot backfill), pruned against live message ids. It
 * rides whole-DB backup snapshots like every table (full-protocol doc correction -
 * the old "never part of backups" claim was wrong). [textHash] lets the writer skip
 * unchanged messages without decoding the vector.
 */
@Entity(
    indices = [
        Index(value = ["conversation_id"]),
        // The serving scan filters/orders on (model, effective_at);
        // without this index every semantic search full-scanned + temp-sorted the whole
        // cache, vector blobs included.
        Index(value = ["model", "effective_at"]),
    ]
)
data class MessageEmbeddingEntity(
    @PrimaryKey
    @ColumnInfo("message_id")
    val messageId: String,
    @ColumnInfo("conversation_id")
    val conversationId: String,
    @ColumnInfo("model")
    val model: String,
    @ColumnInfo("text_hash")
    val textHash: String,
    @ColumnInfo("vector")
    val vector: ByteArray,
    @ColumnInfo("updated_at")
    val updatedAt: Long,
    /**
     * The MESSAGE's own timestamp (epoch ms).
     * The 90-day search window keys on this, not on [updatedAt] (embedding refresh time),
     * so backfill/refresh timing can no longer shift which messages stay searchable.
     * Nullable for rows written before the column existed (migration backfills from
     * updated_at) and for the backfill repair path, which only knows the conversation's
     * time; the query falls back to updated_at when null.
     */
    @ColumnInfo("message_at")
    val messageAt: Long? = null,
    /**
     * Materialized window timestamp: COALESCE(message_at, updated_at)
     * frozen at write time (messageAt ?: now). The serving query used to compute that
     * COALESCE in SQL, which no index can express - every search scanned and temp-sorted
     * the whole cache. NOT NULL with a DEFAULT for the migration; every writer sets a
     * real timestamp, and the migration backfills existing rows from the same COALESCE.
     */
    @ColumnInfo("effective_at", defaultValue = "0")
    val effectiveAt: Long = 0L,
)
