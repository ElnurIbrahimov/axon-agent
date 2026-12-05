package me.rerere.rikkahub.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Artifacts round - a user-saved renderable document produced in chat (HTML/SVG from
 * `run_js` skill results or `eval_javascript` payloads). Content lives in the DB so the
 * existing database-file backup covers artifacts automatically; saving is manual (the
 * preview sheet's Save button), never automatic, so the gallery stays intentional.
 */
@Entity(
    tableName = "artifacts",
    indices = [
        Index(value = ["content_hash"]),
        Index(value = ["created_at"]),
        Index(value = ["pinned"]),
        Index(value = ["parent_id"]),
        Index(value = ["chain_key"]),
    ]
)
data class ArtifactEntity(
    @PrimaryKey
    val id: String,
    @ColumnInfo("title")
    val title: String,
    /** "html" | "svg" (see ARTIFACT_KIND_* in the UI layer). */
    @ColumnInfo("kind")
    val kind: String,
    @ColumnInfo("content")
    val content: String,
    /** sha256 of [content]; dedupe lives in ArtifactRepository.planSave (index is not unique). */
    @ColumnInfo("content_hash")
    val contentHash: String,
    /** Provenance label, e.g. "run_js:virtual-piano" or "eval_javascript". */
    @ColumnInfo("source")
    val source: String,
    @ColumnInfo("conversation_id")
    val conversationId: String? = null,
    @ColumnInfo("pinned")
    val pinned: Boolean = false,
    /** Previous revision in the chain (null = first revision). */
    @ColumnInfo("parent_id")
    val parentId: String? = null,
    /**
     * STABLE revision-family key (the derived title captured at the
     * chain's first save). Head lookups key on this instead of the mutable display
     * [title] so renaming a saved artifact cannot fork its revision chain. Nullable only
     * for rows restored from pre-v53 files that bypassed the backfill.
     */
    @ColumnInfo("chain_key")
    val chainKey: String? = null,
    /** Revision number within the chain; 1 for a fresh document. */
    @ColumnInfo("version", defaultValue = "1")
    val version: Int = 1,
    @ColumnInfo("created_at")
    val createdAt: Long,
    @ColumnInfo("updated_at")
    val updatedAt: Long,
)
