package me.rerere.rikkahub.data.ai.memory

import android.util.Log
import java.time.LocalDate
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.repository.MERGE_LEXICAL_THRESHOLD
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.RevisionRecorder
import me.rerere.rikkahub.data.repository.memoryContentsShareSubject
import me.rerere.rikkahub.data.repository.memoryLexicalOverlap

private const val TAG = "MemoryOps"

/**
 * What one extraction batch did to the store: rows saved or merged into, rows the model updated,
 * journal entries, and the revision each row's first rewrite in this batch wrote ([revisionIds]).
 */
internal data class AppliedMemoryOps(
    val added: List<Int>,
    val updated: List<Int>,
    val journal: Int,
    val revisionIds: Map<Int, Long> = emptyMap(),
) {
    val isEmpty: Boolean get() = added.isEmpty() && updated.isEmpty() && journal == 0
}

/**
 * Applies one extraction batch: adds (merged into a near-duplicate when there is one), model-chosen
 * updates (only for ids the extractor was shown), and journal entries. Shared by the post-turn,
 * merged and compaction extraction paths and by the memory evals, so they all store exactly the
 * same way. [journal] null drops journal ops (evals that do not keep a journal).
 */
internal suspend fun applyMemoryOps(
    ops: List<MemoryOp>,
    offeredIds: Set<Int>,
    memoryAssistantId: String,
    sourceConversationId: String,
    repo: MemoryRepository,
    journal: JournalStore?,
    today: LocalDate = LocalDate.now(),
    provenanceBase: me.rerere.rikkahub.data.ai.memory.belief.Provenance? = null,
    recalledIds: Set<Int> = emptySet(),
    ownerMessage: String? = null,
): AppliedMemoryOps {
    val recorder = RevisionRecorder()
    val applied = withContext(recorder) {
        applyBatch(ops, offeredIds, memoryAssistantId, sourceConversationId, repo, journal, today, provenanceBase, recalledIds, ownerMessage)
    }
    return applied.copy(revisionIds = recorder.firstByMemory.toMap())
}

private suspend fun applyBatch(
    ops: List<MemoryOp>,
    offeredIds: Set<Int>,
    memoryAssistantId: String,
    sourceConversationId: String,
    repo: MemoryRepository,
    journal: JournalStore?,
    today: LocalDate = LocalDate.now(),
    // Batch 1 (plan 1.5/1.6) - where the batch came from (null: his words in this chat), the
    // memories the previous reply used, and his message (the cue a hypercorrection probe re-runs).
    provenanceBase: me.rerere.rikkahub.data.ai.memory.belief.Provenance? = null,
    recalledIds: Set<Int> = emptySet(),
    ownerMessage: String? = null,
): AppliedMemoryOps {
    val added = mutableListOf<Int>()
    val updated = mutableListOf<Int>()
    var journaled = 0
    // L06-1 - rows saved by earlier Add ops in THIS batch: a paraphrase of a just-saved
    // row is invisible to the cosine merge (its embedding is still pending), so the
    // batch keeps its own lexical safety net against same-reply duplicate stacking.
    val batchAdds = mutableListOf<Pair<Int, String>>()
    // A compaction summary retells the old chat, a fact he deleted since included: the same fact is
    // not saved again. One that changed is (the prompt tells the model the difference), and so are
    // his own words in a new message.
    val deletedBefore: (String) -> Boolean =
        if (provenanceBase?.viaCompaction == true) repo.deletedFactCheck(memoryAssistantId) else { _ -> false }
    for (rawOp in ops) {
        val content = when (rawOp) {
            is MemoryOp.Add -> rawOp.content
            is MemoryOp.Update -> rawOp.content
            is MemoryOp.Journal -> null
        }
        if (content != null && deletedBefore(content)) {
            Log.i(TAG, "a compaction summary mentions a memory he deleted: not saved again")
            continue
        }
        // Plan 1.3 - an "update" whose date, number, name or negation differs from the row it
        // would overwrite is saved as an add; the old row is kept and marked possibly outdated
        // at the end of the add branch.
        val supersededId = (rawOp as? MemoryOp.Update)?.id
        val anchorAdd = (rawOp as? MemoryOp.Update)?.let { anchorChangingUpdateAsAdd(it, offeredIds, memoryAssistantId, repo) }
        val op = anchorAdd ?: rawOp
        when (op) {
            is MemoryOp.Add -> {
                // Consolidate: a paraphrase of a batch sibling (see above) or of an
                // existing memory (cosine >= threshold, lexical fallback for rows with
                // no usable vector) merges instead of stacking a duplicate; everything
                // else takes the normal deduped add path. Never across a different date,
                // number, name or negation ("at 7" / "at 8" share every longer word).
                // Memory plan 3.4 - an idea never merges into another row: an idea he had before
                // is linked to it (IdeaMemory.record), so both stay and the receipt can say so.
                val isIdea = op.kind == IDEA_KIND
                // The same subject too, as mergeIfParaphrase and the duplicate scan require: "User
                // lives in Lisbon" and "User's sister lives in Lisbon" share every word that counts.
                val batchSibling = if (isIdea) null else batchAdds.firstOrNull { (_, earlier) ->
                    memoryLexicalOverlap(earlier, op.content) >= MERGE_LEXICAL_THRESHOLD &&
                        memoryContentsShareSubject(earlier, op.content) &&
                        siblingMergeKeepsAnchors(earlier, op.content)
                }
                // False when this op's text was dropped into a sibling that keeps its own wording:
                // the kept row then takes none of this op's marks (slot, kind, entities, day).
                var textKept = true
                val savedId: Int = if (isIdea) {
                    repo.addMemory(
                        assistantId = memoryAssistantId,
                        content = op.content,
                        sourceConversationId = sourceConversationId,
                        provenance = me.rerere.rikkahub.data.ai.memory.belief.extractionProvenance(
                            op, provenanceBase, sourceConversationId,
                        ),
                    ).id
                } else if (batchSibling != null) {
                    val (id, earlier) = batchSibling
                    textKept = op.content.length > earlier.length && runCatching {
                        repo.updateContent(id, op.content, memoryAssistantId, reason = "merge")
                    }.onFailure { Log.w(TAG, "in-batch paraphrase merge failed (#$id)", it) }.isSuccess
                    if (textKept) batchAdds[batchAdds.indexOf(batchSibling)] = id to op.content
                    id
                } else {
                    val saved = repo.reconcileExtracted(
                        assistantId = memoryAssistantId,
                        content = op.content,
                        sourceConversationId = sourceConversationId,
                        provenance = me.rerere.rikkahub.data.ai.memory.belief.extractionProvenance(
                            op, provenanceBase, sourceConversationId,
                        ),
                    )
                    batchAdds += saved.id to saved.content
                    saved.id
                }
                added += savedId
                if (textKept) {
                    // Memory SOTA program - entities + tags ride the same op.
                    if (op.entities.isNotEmpty()) {
                        runCatching {
                            repo.attachEntities(savedId, memoryAssistantId, op.entities)
                        }.onFailure { Log.w(TAG, "entity attach failed", it) }
                    }
                    if (op.tags.isNotEmpty()) {
                        runCatching { repo.mergeTags(savedId, op.tags) }
                            .onFailure { Log.w(TAG, "tag merge failed", it) }
                    }
                    // Phase 4 - the declared type rides the same op.
                    op.kind?.let { kind ->
                        runCatching { repo.setKind(savedId, kind) }
                            .onFailure { Log.w(TAG, "kind tag failed", it) }
                    }
                    op.importance?.let { level ->
                        runCatching { repo.setImportance(savedId, level) }
                            .onFailure { Log.w(TAG, "importance tag failed", it) }
                    }
                    runCatching { applyMarks(repo, savedId, memoryAssistantId, op.slot, op.eventDate, op.fromAssistant) }
                        .onFailure { Log.w(TAG, "slot/event marks failed (#$savedId)", it) }
                }
                if (isIdea) recordIdea(repo, savedId, op.idea, sourceConversationId)
                // An anchor-changing update saved as this add: its old row stays, marked possibly outdated.
                if (anchorAdd != null && supersededId != null && supersededId != savedId) {
                    markSuperseded(repo, supersededId, savedId)
                }
            }
            is MemoryOp.Update -> {
                // Model-chosen update: replaces the record's text wholesale
                // (corrections, supersessions). A hallucinated or out-of-scope id is
                // skipped, never silently added as a duplicate.
                if (!updateAllowedFor(offeredIds, op.id)) {
                    Log.w(TAG, "memory update skipped: id #${op.id} was not offered")
                } else {
                    runCatching {
                        // The extractor declares "conflict" when the old value was no
                        // longer true; the superseded text lands in the revision trail.
                        // Plan 1.6 - reconsolidation: a plain update that would drop a date,
                        // number or name is held back (contradiction note), and a conflict on a
                        // row the previous reply used while sure of it schedules hypercorrection.
                        val rewritten = me.rerere.rikkahub.data.ai.memory.belief.reconsolidateUpdate(
                            repo = repo,
                            op = op,
                            memoryAssistantId = memoryAssistantId,
                            sourceConversationId = sourceConversationId,
                            provenance = me.rerere.rikkahub.data.ai.memory.belief.extractionProvenance(
                                op, provenanceBase, sourceConversationId,
                            ) ?: me.rerere.rikkahub.data.ai.memory.belief.Provenance(
                                me.rerere.rikkahub.data.ai.memory.belief.BeliefSource.SAID,
                                conversationId = sourceConversationId,
                            ),
                            recalledIds = recalledIds,
                            ownerMessage = ownerMessage,
                        )
                        if (!rewritten) return@runCatching
                        // Memory SOTA program - entities + tags ride the same op.
                        if (op.entities.isNotEmpty()) {
                            repo.attachEntities(op.id, memoryAssistantId, op.entities)
                        }
                        if (op.tags.isNotEmpty()) {
                            repo.mergeTags(op.id, op.tags)
                        }
                        op.kind?.let { repo.setKind(op.id, it) }
                        op.importance?.let { repo.setImportance(op.id, it) }
                        applyMarks(repo, op.id, memoryAssistantId, op.slot, op.eventDate, op.fromAssistant)
                        // An updated row holds the current value: a stale mark on it no longer applies.
                        if (op.reason == "conflict") repo.setSuspectStale(op.id, false)
                        updated += op.id
                        if (op.kind == IDEA_KIND) recordIdea(repo, op.id, op.idea, sourceConversationId)
                    }.onFailure { Log.w(TAG, "memory update skipped (#${op.id})", it) }
                }
            }
            is MemoryOp.Journal -> {
                // Phase 4 - a stated decision or prediction goes to the journal and is
                // checked with the owner on its day.
                if (journal == null) continue
                runCatching {
                    journal.addEntry(
                        statement = op.content,
                        type = op.type,
                        category = op.category,
                        confidence = op.confidence,
                        checkBy = journalCheckBy(op.checkBy, today),
                        sourceConversationId = sourceConversationId,
                    )
                    journaled++
                }.onFailure { Log.w(TAG, "journal entry not saved", it) }
            }
        }
    }
    return AppliedMemoryOps(added = added.distinct(), updated = updated.distinct(), journal = journaled)
}

/**
 * M2/M3/M6 - the marks an op carries: its slot (a new value of a slot marks the older rows of that
 * slot as possibly outdated), the day of its event, and whether it is accepted advice.
 */
private suspend fun applyMarks(
    repo: MemoryRepository,
    id: Int,
    assistantId: String,
    slot: String?,
    eventDate: LocalDate?,
    fromAssistant: Boolean,
) {
    if (slot != null) {
        repo.setSlot(id, slot)
        repo.setSuspectStale(id, false)
        val marked = repo.markOlderSlotValues(assistantId, slot, id)
        if (marked.isNotEmpty()) Log.i(TAG, "slot $slot: #$id is newer than ${marked.joinToString { "#$it" }}")
    }
    eventDate?.let { repo.setEventDate(id, it) }
    if (fromAssistant) repo.markFromAssistant(id)
}

/**
 * Plan 1.3 - a batch sibling merge keeps one text and drops the other (the longer one is kept):
 * never across a different date, number, name or negation, and never when the dropped text holds
 * one the kept text lacks.
 */
private fun siblingMergeKeepsAnchors(earlier: String, content: String): Boolean {
    val before = memoryAnchorsOf(earlier)
    val after = memoryAnchorsOf(content)
    if (anchorsConflict(before, after)) return false
    return if (content.length > earlier.length) anchorsCover(kept = after, dropped = before) else anchorsCover(kept = before, dropped = after)
}

/**
 * Plan 1.3 - an extraction "update" that is not a declared conflict, whose date, number, name or
 * negation differs from the row it would overwrite ("dentist March 3" rewritten as "dentist
 * March 5"), may be a second fact rather than a correction, and overwriting lost the first. It is
 * saved as an add instead. Null for a declared conflict, an id that was not offered, a row outside
 * the pool, and an update that keeps the anchors (one that only drops an anchor is left to
 * reconsolidation's BeliefGate).
 */
private suspend fun anchorChangingUpdateAsAdd(
    op: MemoryOp.Update,
    offeredIds: Set<Int>,
    assistantId: String,
    repo: MemoryRepository,
): MemoryOp.Add? {
    if (op.reason == "conflict" || !updateAllowedFor(offeredIds, op.id)) return null
    val stored = try {
        repo.contentInScope(op.id, assistantId)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "anchor check skipped: #${op.id} could not be read", e)
        null
    }
    if (stored == null || !anchorsConflict(memoryAnchorsOf(stored), memoryAnchorsOf(op.content))) return null
    return MemoryOp.Add(
        content = op.content,
        tags = op.tags,
        entities = op.entities,
        kind = op.kind,
        importance = op.importance,
        slot = op.slot,
        eventDate = op.eventDate,
        fromAssistant = op.fromAssistant,
        hedge = op.hedge,
        fromTool = op.fromTool,
        idea = op.idea,
    )
}

/**
 * Memory plan 3.4 - row [id] is one of his ideas: its status, why and revive-if are recorded, with
 * where it was heard (this chat, or a room). A failure is logged; the memory stands.
 */
private suspend fun recordIdea(
    repo: MemoryRepository,
    id: Int,
    meta: me.rerere.rikkahub.data.ai.memory.ideas.IdeaMeta?,
    conversationId: String,
) {
    val ideas = repo.ideas ?: return
    try {
        ideas.record(
            memoryId = id,
            status = meta?.status ?: me.rerere.rikkahub.data.ai.memory.ideas.IdeaStatus.ACTIVE,
            why = meta?.why,
            reviveIf = meta?.reviveIf,
            originType = ideas.chatOriginOf(conversationId),
            originRef = conversationId,
            statusExplicit = meta?.status != null,
        )
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "idea not recorded (#$id)", e)
    }
}

/** The row an anchor-changing update would have overwritten stays, marked possibly outdated. */
private suspend fun markSuperseded(repo: MemoryRepository, oldId: Int, newId: Int) {
    try {
        repo.setSuspectStale(oldId, true)
        Log.i(TAG, "update of #$oldId changes a date, number, name or negation: saved as #$newId, #$oldId marked stale")
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "stale mark failed (#$oldId)", e)
    }
}
