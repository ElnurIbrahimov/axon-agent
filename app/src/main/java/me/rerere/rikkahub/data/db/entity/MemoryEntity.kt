package me.rerere.rikkahub.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(indices = [Index(value = ["assistant_id"])])
data class MemoryEntity(
    @PrimaryKey(true)
    val id: Int = 0,
    @ColumnInfo("assistant_id")
    val assistantId: String,
    @ColumnInfo("content")
    val content: String = "",
    /** Phase 9.1 provenance + recency (v32 schema). Nullable: rows written before the columns existed
     *  (and paths that genuinely don't know a source) carry NULL. */
    @ColumnInfo("created_at")
    val createdAt: Long? = null,
    @ColumnInfo("updated_at")
    val updatedAt: Long? = null,
    @ColumnInfo("last_used_at")
    val lastUsedAt: Long? = null,
    @ColumnInfo("source_conversation_id")
    val sourceConversationId: String? = null,
    /** Wire-up round (v34): embedding of [content] as raw little-endian floats; NULL =
     *  not embedded yet (recency fallback covers these rows). */
    @ColumnInfo("embedding")
    val embedding: ByteArray? = null,
    /** Model id that produced [embedding] - a model change re-embeds lazily (backfill). */
    @ColumnInfo("embedding_model")
    val embeddingModel: String? = null,
    /**
     * Memory round (v36): pinned rows lead ranking and are injected FIRST; the pinned char
     * budget can still skip them.
     */
    @ColumnInfo(name = "pinned", defaultValue = "0")
    val pinned: Boolean = false,
    /** Memory round (v36): how often this row was served to a prompt (usage surface). */
    @ColumnInfo(name = "used_count", defaultValue = "0")
    val usedCount: Int = 0,
    /** Memory SOTA program (v40) - last time this row was acknowledged in the review queue. */
    @ColumnInfo(name = "reviewed_at")
    val reviewedAt: Long? = null,
    /** Memory SOTA program (v41) - comma-joined tags ("work,travel"); null = untagged. */
    @ColumnInfo(name = "tags")
    val tags: String? = null,
)
