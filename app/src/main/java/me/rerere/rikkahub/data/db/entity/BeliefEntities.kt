package me.rerere.rikkahub.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * v63 - how sure Axon is of one memory, and when to test it again. A side table keyed by the
 * memory's id (no FK: it outlives a delete like the revisions do and moves on restore).
 */
@Entity(
    tableName = "memory_belief",
    indices = [Index(value = ["next_test_at"]), Index(value = ["source_type"])],
)
data class MemoryBeliefEntity(
    @PrimaryKey
    @ColumnInfo(name = "memory_id")
    val memoryId: Int,
    /** said / owner / advice / seen / did / inferred. */
    @ColumnInfo(name = "source_type")
    val sourceType: String,
    @ColumnInfo(name = "hedge")
    val hedge: String? = null,
    /** The starting confidence, before any evidence. */
    @ColumnInfo(name = "conf0")
    val conf0: Double,
    @ColumnInfo(name = "confidence")
    val confidence: Double,
    @ColumnInfo(name = "support", defaultValue = "0")
    val support: Int = 0,
    @ColumnInfo(name = "against", defaultValue = "0")
    val against: Int = 0,
    @ColumnInfo(name = "did_k")
    val didK: Int? = null,
    @ColumnInfo(name = "did_n")
    val didN: Int? = null,
    @ColumnInfo(name = "dimension")
    val dimension: String? = null,
    @ColumnInfo(name = "test_json")
    val testJson: String? = null,
    @ColumnInfo(name = "last_tested_at")
    val lastTestedAt: Long? = null,
    @ColumnInfo(name = "next_test_at")
    val nextTestAt: Long? = null,
    @ColumnInfo(name = "test_interval_days")
    val testIntervalDays: Double? = null,
    @ColumnInfo(name = "test_passes", defaultValue = "0")
    val testPasses: Int = 0,
    @ColumnInfo(name = "test_fails", defaultValue = "0")
    val testFails: Int = 0,
    @ColumnInfo(name = "labile_until")
    val labileUntil: Long? = null,
    @ColumnInfo(name = "hyper_stage", defaultValue = "0")
    val hyperStage: Int = 0,
    @ColumnInfo(name = "hyper_due_at")
    val hyperDueAt: Long? = null,
    @ColumnInfo(name = "hyper_revision_id")
    val hyperRevisionId: Long? = null,
    @ColumnInfo(name = "quiet", defaultValue = "0")
    val quiet: Boolean = false,
    @ColumnInfo(name = "asked_at")
    val askedAt: Long? = null,
    @ColumnInfo(name = "lang")
    val lang: String? = null,
    @ColumnInfo(name = "backfilled", defaultValue = "0")
    val backfilled: Boolean = false,
    @ColumnInfo(name = "meta_json")
    val metaJson: String? = null,
    @ColumnInfo(name = "created_at")
    val createdAt: Long,
    @ColumnInfo(name = "updated_at")
    val updatedAt: Long,
)

/**
 * v63 - one piece of evidence for or against a memory. (memory_id, independence_key) is unique,
 * so the same source counted twice is one row.
 */
@Entity(
    tableName = "memory_evidence",
    indices = [
        Index(value = ["memory_id", "independence_key"], unique = true),
        Index(value = ["memory_id"]),
    ],
)
data class MemoryEvidenceEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id")
    val id: Long = 0,
    @ColumnInfo(name = "memory_id")
    val memoryId: Int,
    /** +1 supports, -1 contradicts, 0 neutral. */
    @ColumnInfo(name = "polarity")
    val polarity: Int,
    @ColumnInfo(name = "channel")
    val channel: String,
    @ColumnInfo(name = "independence_key")
    val independenceKey: String,
    @ColumnInfo(name = "weight")
    val weight: Double,
    @ColumnInfo(name = "source_conversation_id")
    val sourceConversationId: String? = null,
    @ColumnInfo(name = "ref")
    val ref: String? = null,
    @ColumnInfo(name = "note")
    val note: String? = null,
    @ColumnInfo(name = "at_ms")
    val atMs: Long,
)

/** v63 - an idea's life: active / parked / abandoned / realized, and what would revive it. */
@Entity(
    tableName = "memory_idea",
    indices = [Index(value = ["status"]), Index(value = ["parent_memory_id"])],
)
data class MemoryIdeaEntity(
    @PrimaryKey
    @ColumnInfo(name = "memory_id")
    val memoryId: Int,
    @ColumnInfo(name = "status")
    val status: String,
    @ColumnInfo(name = "status_reason")
    val statusReason: String? = null,
    @ColumnInfo(name = "origin_type")
    val originType: String,
    @ColumnInfo(name = "origin_ref")
    val originRef: String? = null,
    @ColumnInfo(name = "parent_memory_id")
    val parentMemoryId: Int? = null,
    @ColumnInfo(name = "revival_condition")
    val revivalCondition: String? = null,
    @ColumnInfo(name = "revival_hits_json")
    val revivalHitsJson: String? = null,
    @ColumnInfo(name = "last_checked_at")
    val lastCheckedAt: Long? = null,
    @ColumnInfo(name = "watch_question")
    val watchQuestion: String? = null,
    @ColumnInfo(name = "meta_json")
    val metaJson: String? = null,
    @ColumnInfo(name = "created_at")
    val createdAt: Long,
    @ColumnInfo(name = "updated_at")
    val updatedAt: Long,
)
