package me.rerere.rikkahub.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow
import me.rerere.rikkahub.data.db.entity.MemoryEntity
import me.rerere.rikkahub.data.db.entity.MemoryEntityLinkEntity
import me.rerere.rikkahub.data.db.entity.MemoryEntityRow
import me.rerere.rikkahub.data.db.entity.MemoryRevisionEntity

@Dao
interface MemoryDAO {
    @Query("SELECT * FROM memoryentity WHERE assistant_id = :assistantId")
    fun getMemoriesOfAssistantFlow(assistantId: String): Flow<List<MemoryEntity>>

    @Query("SELECT * FROM memoryentity WHERE assistant_id = :assistantId")
    suspend fun getMemoriesOfAssistant(assistantId: String): List<MemoryEntity>

    /** Ids and text of a pool, without the embedding blobs (the duplicate check). */
    @Query("SELECT id, content FROM memoryentity WHERE assistant_id = :assistantId")
    suspend fun contentsOfAssistant(assistantId: String): List<MemoryContentRow>

    /**
     * A pool's rows with [MemoryEntity.embedding] left null: every column but the vector, which
     * is most of a row's bytes. For readers that never rank by meaning (the memory list, the slot
     * and staleness passes, keyword search); a ranking caller loads the vectors of its candidates
     * with [getByIds].
     */
    @Query(
        "SELECT id, assistant_id, content, created_at, updated_at, last_used_at, source_conversation_id, " +
            "NULL AS embedding, embedding_model, pinned, used_count, reviewed_at, tags " +
            "FROM memoryentity WHERE assistant_id = :assistantId",
    )
    suspend fun memoriesWithoutVectors(assistantId: String): List<MemoryEntity>

    /**
     * A pool's rows for ranking by meaning, in one read: every row, with its vector only when
     * [model] made it (a vector of another model is never ranked, so it is not read) and only for
     * the [cap] pinned and newest such rows, like recall; a row past the cap ranks by its words.
     */
    @Query(
        "SELECT id, assistant_id, content, created_at, updated_at, last_used_at, source_conversation_id, " +
            "CASE WHEN id IN (SELECT id FROM memoryentity WHERE assistant_id = :assistantId " +
            "AND embedding_model = :model AND embedding IS NOT NULL " +
            "ORDER BY pinned DESC, COALESCE(updated_at, created_at, 0) DESC, id DESC LIMIT :cap) " +
            "THEN embedding ELSE NULL END AS embedding, " +
            "embedding_model, pinned, used_count, reviewed_at, tags " +
            "FROM memoryentity WHERE assistant_id = :assistantId",
    )
    suspend fun rankingRows(assistantId: String, model: String, cap: Int): List<MemoryEntity>

    /**
     * The recall scan, bounded in SQL instead of after the fact.
     *
     * `getMemoriesOfAssistant` is `SELECT *` with no LIMIT and `embedding` is a float32 BLOB in
     * the same row, so a recall deserialised every vector in the scope (6-12 MB at 2 000 rows)
     * before `RECALL_SCAN_CAP` threw most of them away. Pinned rows first, then newest, so the
     * bounded set is the same one the old post-hoc cap kept; rows of one age by id, so it is the same
     * set every time (as [rankingRows]). A vector is read only when [model] made it: one of another
     * model is never ranked (null: no model, no vector read).
     */
    @Query(
        "SELECT id, assistant_id, content, created_at, updated_at, last_used_at, source_conversation_id, " +
            "CASE WHEN embedding_model = :model THEN embedding ELSE NULL END AS embedding, " +
            "embedding_model, pinned, used_count, reviewed_at, tags " +
            "FROM memoryentity WHERE assistant_id = :assistantId " +
            "ORDER BY pinned DESC, COALESCE(updated_at, created_at, 0) DESC, id DESC LIMIT :limit",
    )
    suspend fun recallScan(assistantId: String, model: String?, limit: Int): List<MemoryEntity>

    @Query("SELECT COUNT(*) FROM memoryentity WHERE assistant_id = :assistantId")
    suspend fun countOfAssistant(assistantId: String): Int

    /** Phase 9.2 - stamp which memories were injected (DB-side only, prompt-bytes safe).
     *  v36 adds the usage counter: every serve increments used_count for the usage surface. */
    @Query("UPDATE memoryentity SET last_used_at = :usedAtMs, used_count = used_count + 1 WHERE id IN (:ids)")
    suspend fun markUsed(ids: List<Int>, usedAtMs: Long)

    /** Memory round (v36) - pin/unpin a row (honored by recall and the prompt budget). */
    @Query("UPDATE memoryentity SET pinned = :pinned WHERE id = :id")
    suspend fun setPinned(id: Int, pinned: Boolean)

    @Query("SELECT * FROM memoryentity WHERE id = :id")
    suspend fun getMemoryById(id: Int): MemoryEntity?

    /** SOTA round - resolves the ids a recall annotation carries to their live rows. */
    @Query("SELECT * FROM memoryentity WHERE id IN (:ids)")
    suspend fun getByIds(ids: List<Int>): List<MemoryEntity>

    @Insert
    suspend fun insertMemory(memory: MemoryEntity): Long

    /**
     * Persist an edit and drop the old vector in one statement: a failed
     * fire-and-forget re-embed then leaves embedding NULL, which the backfill can repair
     * (a kept blob would rank the row by its pre-edit text forever).
     */
    @Query("UPDATE memoryentity SET content = :content, updated_at = :updatedAt, embedding = NULL, embedding_model = NULL WHERE id = :id")
    suspend fun updateContentClearingEmbedding(id: Int, content: String, updatedAt: Long)

    @Query("DELETE FROM memoryentity WHERE id = :id")
    suspend fun deleteMemory(id: Int)

    /**
     * Landmine guard: this raw delete skips the revision trail and leaks
     * entity links. Use MemoryRepository.deleteMemoriesOfAssistant (revision-aware)
     * instead.
     */
    @Deprecated("Use MemoryRepository.deleteMemoriesOfAssistant (revision-aware)")
    @Query("DELETE FROM memoryentity WHERE assistant_id = :assistantId")
    suspend fun deleteMemoriesOfAssistant(assistantId: String)

    /** Wire-up round (v34): store the embedding blob + its model id for one memory. */
    @Query("UPDATE memoryentity SET embedding = :embedding, embedding_model = :model WHERE id = :id")
    suspend fun updateEmbedding(id: Int, embedding: ByteArray?, model: String?)

    /**
     * Backfill candidate rows, oldest first: never-embedded memories, or rows embedded by a
     * DIFFERENT model than the one now resolved. A model change must
     * re-embed; otherwise foreign vectors keep mixing spaces at rank time.
     */
    @Query(
        "SELECT * FROM memoryentity WHERE (embedding IS NULL OR embedding_model IS NULL OR embedding_model != :model) " +
            // A row this model refused (embedRefusedMarker) waits for an edit or another model.
            "AND (embedding_model IS NULL OR embedding_model != 'embed_failed:' || :model) ORDER BY id ASC LIMIT :limit",
    )
    suspend fun getMemoriesNeedingEmbedding(model: String, limit: Int): List<MemoryEntity>

    /**
     * Vectors stored under [legacyKey] (the bare model name older builds keyed them by) that are
     * [bytes] long are relabelled [key], once the caller has checked one of them is in [key]'s
     * space; they need no new call. A vector of another size stays under its old label and is
     * embedded again.
     */
    @Query(
        "UPDATE memoryentity SET embedding_model = :key WHERE embedding_model = :legacyKey " +
            "AND embedding IS NOT NULL AND length(embedding) = :bytes",
    )
    suspend fun adoptLegacyEmbeddings(legacyKey: String, key: String, bytes: Int): Int

    /** The oldest row with a vector stored under [legacyKey]: the one the adoption check embeds again. */
    @Query("SELECT * FROM memoryentity WHERE embedding_model = :legacyKey AND embedding IS NOT NULL ORDER BY id ASC LIMIT 1")
    suspend fun firstEmbeddedUnder(legacyKey: String): MemoryEntity?

    // ---- Memory SOTA program (v40) - revision trail ----

    @Insert
    suspend fun insertRevision(revision: MemoryRevisionEntity): Long

    /** Full history of one memory, newest first. */
    @Query("SELECT * FROM memory_revision WHERE memory_id = :memoryId ORDER BY valid_to DESC, id DESC")
    suspend fun revisionsFor(memoryId: Int): List<MemoryRevisionEntity>

    @Query("SELECT * FROM memory_revision WHERE id = :id")
    suspend fun getRevision(id: Long): MemoryRevisionEntity?

    /** Revisions superseded since [sinceMs] for a bounded id set (recall "previous" lines). */
    @Query(
        // Exclude "delete" revisions: consolidation re-points a
        // merged-away row's whole trail (including the delete that preserved its final text) at
        // the survivor, so the newest revision of a LIVE row could be a delete carrying a
        // DIFFERENT memory's text - rendered as "Delete - <other fact>" in History and injected
        // as the `previous` line for 90 days. A delete is never a supersession of a live row.
        "SELECT * FROM memory_revision WHERE memory_id IN (:ids) AND valid_to >= :sinceMs " +
            "AND reason != 'delete' ORDER BY valid_to DESC, id DESC"
    )
    suspend fun recentRevisionsFor(ids: List<Int>, sinceMs: Long): List<MemoryRevisionEntity>

    /** Undo-delete support (P7): move a deleted row's trail onto its restored id. */
    @Query("UPDATE memory_revision SET memory_id = :toId WHERE memory_id = :fromId")
    suspend fun reassignRevisions(fromId: Int, toId: Int)

    /**
     * Consolidation moves the loser's history onto the survivor, but
     * the loser's `delete` row must stay behind: it carries the loser's final text, and re-pointing
     * it made the survivor's own History open with "Delete - <a different fact>" plus a Restore
     * button that would write that text into the survivor.
     */
    @Query(
        "UPDATE memory_revision SET memory_id = :toId WHERE memory_id = :fromId AND reason != 'delete'"
    )
    suspend fun reassignNonDeleteRevisions(fromId: Int, toId: Int)

    /**
     * When a conversation is deleted, the facts learned in it stay (a
     * memory is meant to outlive the chat it came from) but the provenance pointer must not keep
     * naming a row that no longer exists. EPHEMERAL_SCRUB_TARGETS already treats this column as
     * conversation-referencing; the delete path did not.
     */
    @Query("UPDATE MemoryEntity SET source_conversation_id = NULL WHERE source_conversation_id = :conversationId")
    suspend fun clearSourceConversation(conversationId: String): Int

    /** The same for the revision ledger. */
    @Query("UPDATE memory_revision SET source_conversation_id = NULL WHERE source_conversation_id = :conversationId")
    suspend fun clearRevisionSourceConversation(conversationId: String): Int

    @Query("UPDATE OR IGNORE memory_entity_link SET memory_id = :toId WHERE memory_id = :fromId")
    suspend fun reassignLinks(fromId: Int, toId: Int)

    /**
     * The trail was unbounded (and consolidation compounds it onto
     * survivors). Keep the newest 50 revisions per memory plus everything inside the
     * 180-day window. The correlated NOT IN was validated against SQLite directly.
     */
    @Query(
        "DELETE FROM memory_revision WHERE valid_to < :cutoff AND id NOT IN (" +
            "SELECT id FROM memory_revision r WHERE r.memory_id = memory_revision.memory_id " +
            "ORDER BY valid_to DESC, id DESC LIMIT 50)"
    )
    suspend fun pruneRevisions(cutoff: Long): Int

    /** Review queue (P5): acknowledge a row so it leaves the stale set. */
    @Query("UPDATE memoryentity SET reviewed_at = :reviewedAt WHERE id = :id")
    suspend fun setReviewedAt(id: Int, reviewedAt: Long)

    /** When [memoryId]'s text was last replaced for [reason]; null when it never was. */
    @Query("SELECT MAX(valid_to) FROM memory_revision WHERE memory_id = :memoryId AND reason = :reason")
    suspend fun lastRevisedAt(memoryId: Int, reason: String): Long?

    /**
     * When the profile stored in [profileScope] last lost something: a deleted memory's sentences
     * (its newest "forget" revision), or the whole of it (its newest row in "Recently deleted").
     */
    @Query(
        "SELECT MAX(forgot_at) FROM (" +
            "SELECT r.valid_to AS forgot_at FROM memory_revision r INNER JOIN memoryentity m ON m.id = r.memory_id " +
            "WHERE m.assistant_id = :profileScope AND r.reason = 'forget' " +
            "UNION ALL SELECT t.deleted_at AS forgot_at FROM memory_trash t WHERE t.assistant_id = :profileScope)",
    )
    suspend fun profileForgotAt(profileScope: String): Long?

    // ---- Memory SOTA program (v41) - entities, links, tags ----

    @Query("UPDATE memory_entities SET type = :type WHERE id = :id")
    suspend fun setEntityType(id: Long, type: String)

    @Query("SELECT * FROM memory_entities WHERE assistant_id = :assistantId AND normalized_name = :normalized LIMIT 1")
    suspend fun getEntityByNormalized(assistantId: String, normalized: String): MemoryEntityRow?

    @Insert
    suspend fun insertEntity(entity: MemoryEntityRow): Long

    // ---- F10 - re-keying entities stored under an older normalisation ----

    @Query("SELECT * FROM memory_entities")
    suspend fun allEntities(): List<MemoryEntityRow>

    @Query("UPDATE memory_entities SET normalized_name = :normalized WHERE id = :id")
    suspend fun setEntityNormalized(id: Long, normalized: String)

    /** Links already on [toId] stay where they are (the pair is unique); the rest move. */
    @Query("UPDATE OR IGNORE memory_entity_link SET entity_id = :toId WHERE entity_id = :fromId")
    suspend fun reassignEntityLinks(fromId: Long, toId: Long)

    @Query("DELETE FROM memory_entity_link WHERE entity_id = :entityId")
    suspend fun deleteEntityLinks(entityId: Long)

    /** M4 - one memory's link to one entity (moving it in a split). */
    @Query("DELETE FROM memory_entity_link WHERE memory_id = :memoryId AND entity_id = :entityId")
    suspend fun deleteEntityLink(memoryId: Int, entityId: Long)

    @Query("DELETE FROM memory_entities WHERE id = :entityId")
    suspend fun deleteEntity(entityId: Long)

    /** SOTA plan 1.1 - timeline substrate: most recently touched memories across assistants (never the daily profile rows). */
    @Query("SELECT * FROM memoryentity WHERE assistant_id NOT LIKE 'profile:%' ORDER BY COALESCE(updated_at, created_at, 0) DESC LIMIT :limit")
    suspend fun recentAll(limit: Int): List<MemoryEntity>

    @Query(
        "SELECT e.* FROM memory_entities e WHERE e.assistant_id = :assistantId " +
            "AND EXISTS (SELECT 1 FROM memory_entity_link l INNER JOIN memoryentity m " +
            "ON m.id = l.memory_id WHERE l.entity_id = e.id) ORDER BY e.name ASC"
    )
    suspend fun entitiesOfAssistant(assistantId: String): List<MemoryEntityRow>

    @Insert(onConflict = androidx.room.OnConflictStrategy.IGNORE)
    suspend fun insertEntityLink(link: MemoryEntityLinkEntity): Long

    /**
     * Entity names per memory for the lexical arm: a memory about "my sister"
     * linked to entity "Nigar" must be reachable by the query "Nigar". One query per
     * ranking call.
     */
    @Query(
        "SELECT l.memory_id AS memoryId, e.name AS entityName FROM memory_entity_link l " +
            "INNER JOIN memory_entities e ON e.id = l.entity_id WHERE e.assistant_id = :assistantId"
    )
    suspend fun entityNamesByMemory(assistantId: String): List<MemoryEntityNameRow>

    /**
     * Isolation is structural now, not caller discipline.
     *
     * The old join read `memory_entity_link` only, so one mismatched link (a memory of assistant A
     * pointing at an entity of assistant B) surfaced B's entity into A's prompt AND fed it to the
     * used_count stamp. Requiring both rows to belong to the same assistant makes a bad link
     * return nothing instead of leaking.
     */
    @Query(
        "SELECT e.* FROM memory_entities e " +
            "INNER JOIN memory_entity_link l ON l.entity_id = e.id " +
            "INNER JOIN memoryentity m ON m.id = l.memory_id " +
            "WHERE l.memory_id = :memoryId AND m.assistant_id = e.assistant_id " +
            "ORDER BY e.name ASC",
    )
    suspend fun entitiesForMemory(memoryId: Int): List<MemoryEntityRow>

    /** The memory's owning assistant, for the link-time scope assert. */
    @Query("SELECT assistant_id FROM memoryentity WHERE id = :memoryId")
    suspend fun assistantIdOfMemory(memoryId: Int): String?

    @Query(
        "SELECT m.* FROM memoryentity m INNER JOIN memory_entity_link l ON l.memory_id = m.id " +
            "WHERE l.entity_id = :entityId"
    )
    suspend fun memoriesForEntity(entityId: Long): List<MemoryEntity>

    @Query("UPDATE memoryentity SET tags = :tags WHERE id = :id")
    suspend fun setTags(id: Int, tags: String?)

    /**
     * Memory SOTA program - replace a row's content while preserving the replaced text as a
     * revision, in one transaction: a crash can never leave a revision without its edit (or
     * an edit that silently dropped the text it replaced). Returns the revision's id; null when
     * the row is gone.
     */
    @Transaction
    suspend fun updateContentWithRevision(
        id: Int,
        content: String,
        updatedAt: Long,
        reason: String,
    ): Long? {
        val old = getMemoryById(id) ?: return null
        val revisionId = insertRevision(
            MemoryRevisionEntity(
                memoryId = id,
                content = old.content,
                validFrom = old.updatedAt ?: old.createdAt,
                validTo = updatedAt,
                reason = reason,
                sourceConversationId = old.sourceConversationId,
                createdAt = updatedAt,
            )
        )
        updateContentClearingEmbedding(id, content, updatedAt)
        return revisionId
    }

    /** Same contract for delete: the final text is preserved before the row disappears.
     *  Entity links are dropped in the same transaction (the
     *  link table has no FK cascade, so delete paths leaked orphan rows). Returns false
     *  when the id does not exist (the memory tool used to answer success
     *  for a hallucinated id). */
    @Transaction
    suspend fun deleteMemoryWithRevision(
        id: Int,
        deletedAt: Long,
        reason: me.rerere.rikkahub.data.db.entity.MemoryTrashReason =
            me.rerere.rikkahub.data.db.entity.MemoryTrashReason.DELETED,
    ): Boolean {
        val old = getMemoryById(id) ?: return false
        // Every delete lands in "Recently deleted" first (v60), with what a restore needs: its
        // pool, tags, pin and entity links. Same transaction, so no delete can skip the bin.
        insertTrash(
            me.rerere.rikkahub.data.db.entity.MemoryTrashEntity(
                originalId = id,
                assistantId = old.assistantId,
                content = old.content,
                tags = old.tags,
                pinned = old.pinned,
                createdAt = old.createdAt,
                sourceConversationId = old.sourceConversationId,
                entityIds = entityIdsForMemory(id).joinToString(","),
                deletedAt = deletedAt,
                reason = reason.wire,
            )
        )
        insertRevision(
            MemoryRevisionEntity(
                memoryId = id,
                content = old.content,
                validFrom = old.updatedAt ?: old.createdAt,
                validTo = deletedAt,
                reason = "delete",
                sourceConversationId = old.sourceConversationId,
                createdAt = deletedAt,
            )
        )
        deleteLinksForMemory(id)
        deleteMemory(id)
        return true
    }

    /**
     * Removes a row Axon wrote from others (a nightly summary), with its links and its whole trail, and
     * leaves nothing in "Recently deleted": one of its sources was deleted, so a kept copy would hold
     * that text, and a summary in the bin means the owner wants none for that name.
     */
    @Transaction
    suspend fun eraseMemory(id: Int) {
        deleteRevisionsOf(id)
        deleteLinksForMemory(id)
        deleteMemory(id)
    }

    @Query("DELETE FROM memory_revision WHERE memory_id = :memoryId")
    suspend fun deleteRevisionsOf(memoryId: Int): Int

    @Insert
    suspend fun insertTrash(row: me.rerere.rikkahub.data.db.entity.MemoryTrashEntity): Long

    /** "Recently deleted" for the given pools, newest first. */
    @Query("SELECT * FROM memory_trash WHERE assistant_id IN (:scopes) ORDER BY deleted_at DESC")
    suspend fun trashFor(scopes: List<String>): List<me.rerere.rikkahub.data.db.entity.MemoryTrashEntity>

    @Query("SELECT * FROM memory_trash WHERE id = :id")
    suspend fun trashById(id: Long): me.rerere.rikkahub.data.db.entity.MemoryTrashEntity?

    /** Every pool with memories in "Recently deleted": how many, and the newest delete. */
    @Query(
        "SELECT assistant_id AS assistantId, COUNT(*) AS count, MAX(deleted_at) AS deletedAt " +
            "FROM memory_trash GROUP BY assistant_id",
    )
    suspend fun trashPools(): List<MemoryTrashPool>

    @Query("DELETE FROM memory_trash WHERE id = :id")
    suspend fun deleteTrash(id: Long)

    /** Empties the bin of everything deleted before [cutoff]; returns how many rows went. */
    @Query("DELETE FROM memory_trash WHERE deleted_at < :cutoff")
    suspend fun pruneTrash(cutoff: Long): Int

    /**
     * Revisions of memories gone for good: neither live nor in "Recently deleted". A delete keeps
     * the text as a `delete` revision for the bin's undo; once the bin lets go, so does the trail.
     */
    @Query(
        "DELETE FROM memory_revision WHERE memory_id NOT IN (SELECT id FROM memoryentity) " +
            "AND memory_id NOT IN (SELECT original_id FROM memory_trash)"
    )
    suspend fun pruneOrphanRevisions(): Int

    /** Drop a memory's entity links with the row itself. */
    @Query("DELETE FROM memory_entity_link WHERE memory_id = :memoryId")
    suspend fun deleteLinksForMemory(memoryId: Int)

    /** Link ids for capture-before-delete (undo re-attaches them). */
    @Query("SELECT entity_id FROM memory_entity_link WHERE memory_id = :memoryId")
    suspend fun entityIdsForMemory(memoryId: Int): List<Long>

    /**
     * Entity rows left behind when their last link
     * is removed (delete / consolidation drop links, never entities; the EXISTS filter in
     * entity queries hides them). Called from the daily maintenance pass.
     */
    /**
     * Only rows older than [createdBefore] are orphan candidates: a brand-new
     * entity between insertEntity and insertEntityLink looked link-less to the nightly
     * prune and could be deleted mid-attach (leaving a dangling link).
     */
    @Query(
        "DELETE FROM memory_entities WHERE created_at < :createdBefore AND id NOT IN " +
            "(SELECT DISTINCT entity_id FROM memory_entity_link)"
    )
    suspend fun pruneOrphanEntities(createdBefore: Long): Int

    /** Phase 4 - what the nightly decay reads (no vectors); profile rows excluded. */
    @Query(
        "SELECT id, pinned, used_count AS usedCount, created_at AS createdAt, updated_at AS updatedAt, " +
            "last_used_at AS lastUsedAt, tags, reviewed_at AS reviewedAt, content FROM memoryentity " +
            "WHERE assistant_id NOT LIKE :profilePattern",
    )
    suspend fun decayRows(profilePattern: String): List<MemoryDecayRow>

    /** D-9 program Phase 9 - memories recorded in [startMs, endMs) for the recap. */
    @Query("SELECT COUNT(*) FROM memoryentity WHERE created_at >= :startMs AND created_at < :endMs")
    suspend fun countCreatedBetween(startMs: Long, endMs: Long): Int
}

/** Projection row for [MemoryDAO.contentsOfAssistant]. */
data class MemoryContentRow(val id: Int, val content: String)

/** Projection row for [MemoryDAO.trashPools]. */
data class MemoryTrashPool(val assistantId: String, val count: Int, val deletedAt: Long)

/** Projection row for [MemoryDAO.decayRows] (Phase 4). */
data class MemoryDecayRow(
    val id: Int,
    val pinned: Boolean,
    val usedCount: Int,
    val createdAt: Long?,
    val updatedAt: Long?,
    val lastUsedAt: Long?,
    val tags: String?,
    /** A review ("keep") counts as a touch, so a row the owner just kept does not fade tonight. */
    val reviewedAt: Long? = null,
    /** Read for the health-fact exemption (see mentionsHealth). */
    val content: String = "",
)

/** Projection row for [MemoryDAO.entityNamesByMemory]. */
data class MemoryEntityNameRow(
    val memoryId: Int,
    val entityName: String,
)
