package me.rerere.rikkahub.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import me.rerere.rikkahub.data.db.entity.MemoryBeliefEntity
import me.rerere.rikkahub.data.db.entity.MemoryEvidenceEntity
import me.rerere.rikkahub.data.db.entity.MemoryIdeaEntity
import me.rerere.rikkahub.data.db.entity.SelfModelEntity

/**
 * v63 - the side tables of a memory (belief, evidence, idea) and the self-model. No FKs to
 * `memoryentity`: rows are moved by hand with [reassign] when a memory comes back under a new id.
 */
@Dao
abstract class BeliefDao {

    // memory_belief

    @Upsert
    abstract suspend fun upsertBelief(row: MemoryBeliefEntity)

    @Query("SELECT * FROM memory_belief WHERE memory_id = :memoryId")
    abstract suspend fun getBelief(memoryId: Int): MemoryBeliefEntity?

    @Query("SELECT * FROM memory_belief WHERE memory_id IN (:memoryIds)")
    abstract suspend fun beliefsFor(memoryIds: List<Int>): List<MemoryBeliefEntity>

    @Query("SELECT * FROM memory_belief")
    abstract suspend fun allBeliefs(): List<MemoryBeliefEntity>

    @Query("DELETE FROM memory_belief WHERE memory_id = :memoryId")
    abstract suspend fun deleteBelief(memoryId: Int)

    /** OR IGNORE: a target that already has its own belief keeps it. */
    @Query("UPDATE OR IGNORE memory_belief SET memory_id = :newMemoryId WHERE memory_id = :oldMemoryId")
    abstract suspend fun reassignBelief(oldMemoryId: Int, newMemoryId: Int): Int

    /** IGNORE: a belief already there is never overwritten; returns -1 when it was. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract suspend fun insertBeliefIfAbsent(row: MemoryBeliefEntity): Long

    /** The backfill's batch insert; -1 for each row whose memory already had a belief. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract suspend fun insertBeliefsIfAbsent(rows: List<MemoryBeliefEntity>): List<Long>

    /** Beliefs whose spaced re-test is due by [nowMs], the most overdue first. */
    @Query(
        "SELECT * FROM memory_belief WHERE next_test_at IS NOT NULL AND next_test_at <= :nowMs " +
            "ORDER BY next_test_at ASC LIMIT :limit",
    )
    abstract suspend fun dueTests(nowMs: Long, limit: Int): List<MemoryBeliefEntity>

    /** Corrections whose next recall probe is due by [nowMs], the most overdue first. */
    @Query(
        "SELECT * FROM memory_belief WHERE hyper_stage > 0 AND hyper_due_at IS NOT NULL AND hyper_due_at <= :nowMs " +
            "ORDER BY hyper_due_at ASC LIMIT :limit",
    )
    abstract suspend fun dueHypercorrections(nowMs: Long, limit: Int): List<MemoryBeliefEntity>

    // The orphan prune: which memory ids the side tables name, and which memories still exist.

    @Query("SELECT memory_id FROM memory_belief")
    abstract suspend fun beliefMemoryIds(): List<Int>

    @Query("SELECT DISTINCT memory_id FROM memory_evidence")
    abstract suspend fun evidenceMemoryIds(): List<Int>

    @Query("SELECT memory_id FROM memory_idea")
    abstract suspend fun ideaMemoryIds(): List<Int>

    /** Every live memory id, the profile rows included. */
    @Query("SELECT id FROM memoryentity")
    abstract suspend fun liveMemoryIds(): List<Int>

    /** The ids memories in "Recently deleted" had; a restore brings their rows back. */
    @Query("SELECT original_id FROM memory_trash")
    abstract suspend fun trashedMemoryIds(): List<Int>

    // memory_evidence

    /** IGNORE: the same (memory, independence key) counts once; returns -1 when deduped. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract suspend fun insertEvidence(row: MemoryEvidenceEntity): Long

    @Query("SELECT * FROM memory_evidence WHERE id = :id")
    abstract suspend fun getEvidence(id: Long): MemoryEvidenceEntity?

    @Query("SELECT * FROM memory_evidence WHERE memory_id = :memoryId ORDER BY at_ms ASC")
    abstract suspend fun evidenceFor(memoryId: Int): List<MemoryEvidenceEntity>

    @Query("DELETE FROM memory_evidence WHERE id = :id")
    abstract suspend fun deleteEvidence(id: Long)

    @Query("DELETE FROM memory_evidence WHERE memory_id = :memoryId")
    abstract suspend fun deleteEvidenceFor(memoryId: Int)

    /** Evidence that moves confidence; neutral notes (polarity 0) are kept as history. */
    @Query("DELETE FROM memory_evidence WHERE memory_id = :memoryId AND polarity != 0")
    abstract suspend fun deleteSignedEvidenceFor(memoryId: Int)

    @Query("UPDATE memory_evidence SET source_conversation_id = NULL WHERE source_conversation_id = :conversationId")
    abstract suspend fun clearEvidenceConversation(conversationId: String): Int

    /** OR IGNORE: evidence the target already holds under the same key stays where it was. */
    @Query("UPDATE OR IGNORE memory_evidence SET memory_id = :newMemoryId WHERE memory_id = :oldMemoryId")
    abstract suspend fun reassignEvidence(oldMemoryId: Int, newMemoryId: Int): Int

    // memory_idea

    @Upsert
    abstract suspend fun upsertIdea(row: MemoryIdeaEntity)

    @Query("SELECT * FROM memory_idea WHERE memory_id = :memoryId")
    abstract suspend fun getIdea(memoryId: Int): MemoryIdeaEntity?

    @Query("SELECT * FROM memory_idea WHERE status = :status ORDER BY updated_at DESC")
    abstract suspend fun ideasByStatus(status: String): List<MemoryIdeaEntity>

    @Query("SELECT * FROM memory_idea")
    abstract suspend fun allIdeas(): List<MemoryIdeaEntity>

    @Query("DELETE FROM memory_idea WHERE memory_id = :memoryId")
    abstract suspend fun deleteIdea(memoryId: Int)

    @Query("UPDATE OR IGNORE memory_idea SET memory_id = :newMemoryId WHERE memory_id = :oldMemoryId")
    abstract suspend fun reassignIdea(oldMemoryId: Int, newMemoryId: Int): Int

    /** Moves a memory's belief, evidence and idea rows to [newMemoryId]. */
    @Transaction
    open suspend fun reassign(oldMemoryId: Int, newMemoryId: Int) {
        if (oldMemoryId == newMemoryId) return
        reassignBelief(oldMemoryId, newMemoryId)
        reassignEvidence(oldMemoryId, newMemoryId)
        reassignIdea(oldMemoryId, newMemoryId)
    }

    // self_model

    @Upsert
    abstract suspend fun upsertSelfModel(row: SelfModelEntity)

    @Query("SELECT * FROM self_model WHERE scope = :scope")
    abstract suspend fun getSelfModel(scope: String): SelfModelEntity?

    @Query("SELECT * FROM self_model")
    abstract suspend fun allSelfModels(): List<SelfModelEntity>

    @Query("DELETE FROM self_model WHERE scope = :scope")
    abstract suspend fun deleteSelfModel(scope: String)
}
