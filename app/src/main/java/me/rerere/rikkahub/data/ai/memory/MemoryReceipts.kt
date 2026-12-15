package me.rerere.rikkahub.data.ai.memory

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import me.rerere.rikkahub.data.repository.MemoryRepository

/**
 * M7a - one memory a reply's extraction saved ([updated] false) or rewrote. Memory plan 3.4 - a new
 * idea he had before carries [reinvention]: when and where, and why it was parked.
 */
data class NotedMemory(
    val id: Int,
    val content: String,
    val updated: Boolean,
    val reinvention: me.rerere.rikkahub.data.ai.memory.ideas.ReinventionNote? = null,
    /** The revision this batch's rewrite wrote (the text before it); Undo restores this one. */
    val revisionId: Long? = null,
)

/**
 * M7a - what the memory extraction after a reply noted, shown under that reply as
 * "Noted: ... · Undo · Edit". The owner used to learn a memory was saved only by finding it
 * on the memory page later. Process-scoped and keyed by the reply's message id: a receipt is a
 * moment's courtesy, not a record (the memory page and its history are the record).
 */
object MemoryReceipts {
    private val receipts = MutableStateFlow<Map<String, List<NotedMemory>>>(emptyMap())

    /** Receipts kept at once; the oldest go first. */
    private const val MAX_KEPT = 20

    fun observe(messageId: String): Flow<List<NotedMemory>?> = receipts.map { it[messageId] }.distinctUntilChanged()

    fun current(messageId: String): List<NotedMemory>? = receipts.value[messageId]

    fun post(messageId: String, items: List<NotedMemory>) {
        if (items.isEmpty()) return
        receipts.update { all -> (all - messageId + (messageId to items)).entries.toList().takeLast(MAX_KEPT).associate { it.key to it.value } }
    }

    fun dismiss(messageId: String) {
        receipts.update { it - messageId }
    }

    fun clear() {
        receipts.value = emptyMap()
    }
}

/**
 * Undoes one noted memory: a new one is deleted (it lands in Recently deleted), a rewritten one
 * goes back to its text before the rewrite, even when a later turn or the night changed it since
 * (the newest revision would roll back that later step instead). Returns false when there was
 * nothing to undo.
 */
internal suspend fun undoNoted(repo: MemoryRepository, noted: NotedMemory): Boolean =
    if (!noted.updated) {
        repo.deleteMemory(noted.id)
    } else {
        val revisions = repo.revisionsFor(noted.id)
        val before = revisions.firstOrNull { it.id == noted.revisionId } ?: revisions.maxByOrNull { it.id }
        before != null && repo.restoreRevision(noted.id, before.id) != null
    }

/**
 * His fix of a noted memory from the receipt's Edit: his own words, like every other edit surface
 * (the belief re-anchors on what he typed) with a note of the text it replaced.
 */
internal suspend fun editNoted(repo: MemoryRepository, noted: NotedMemory, text: String) {
    val before = repo.getByIds(listOf(noted.id)).firstOrNull()?.content ?: noted.content
    repo.updateContent(
        noted.id,
        text.trim(),
        provenance = me.rerere.rikkahub.data.ai.memory.belief.Provenance(me.rerere.rikkahub.data.ai.memory.belief.BeliefSource.OWNER),
    )
    if (text.trim() != before) me.rerere.rikkahub.data.ai.memory.belief.OwnerEvidence.edited(repo, noted.id, before)
}

/**
 * What an extraction batch that started at [sinceMs] really changed: rows it created (undo deletes
 * them) and rows it rewrote (undo restores the text before). An add merged into an older row
 * without changing it noted nothing, and an older row must never be offered for deletion.
 */
internal suspend fun notedFrom(repo: MemoryRepository, applied: AppliedMemoryOps, sinceMs: Long): List<NotedMemory> {
    val ids = (applied.added + applied.updated).distinct()
    if (ids.isEmpty()) return emptyList()
    val rows = repo.getByIds(ids).associateBy { it.id }
    return ids.mapNotNull { id ->
        val row = rows[id] ?: return@mapNotNull null
        when {
            (row.createdAt ?: 0L) >= sinceMs -> NotedMemory(row.id, row.content, updated = false, reinvention = reinventionNoteOf(repo, row.id))
            // The revision this batch's own rewrite wrote; none when the batch left the row unchanged.
            else -> applied.revisionIds[row.id]?.let { NotedMemory(row.id, row.content, updated = true, revisionId = it) }
        }
    }
}

/** Memory plan 3.4 - the older idea a new row re-invents, for the receipt; null when none (or unreadable, logged). */
private suspend fun reinventionNoteOf(repo: MemoryRepository, id: Int): me.rerere.rikkahub.data.ai.memory.ideas.ReinventionNote? {
    val ideas = repo.ideas ?: return null
    return try {
        ideas.reinventionNote(id)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        android.util.Log.w("MemoryReceipts", "re-invention note unavailable for #$id", e)
        null
    }
}

/**
 * Applies one post-turn extraction batch and puts "Noted · Undo · Edit" under the reply [replyId].
 * Both post-turn paths (memories alone, and memories with commitments in one call, the default)
 * go through here: the merged path used to skip the receipt entirely. Updates may only target
 * the [offers] the extractor was shown.
 */
internal suspend fun applyAndNote(
    ops: List<MemoryOp>,
    offers: List<Pair<Int, String>>,
    memoryAssistantId: String,
    sourceConversationId: String,
    replyId: String?,
    repo: MemoryRepository,
    journal: JournalStore?,
    // Plan 1.5/1.6 - where the facts came from, the memories the previous reply used, his message.
    provenanceBase: me.rerere.rikkahub.data.ai.memory.belief.Provenance? = null,
    recalledIds: Set<Int> = emptySet(),
    ownerMessage: String? = null,
): List<NotedMemory> {
    val since = System.currentTimeMillis()
    val applied = applyMemoryOps(
        ops = ops,
        offeredIds = updatableOfferIds(offers),
        memoryAssistantId = memoryAssistantId,
        sourceConversationId = sourceConversationId,
        repo = repo,
        journal = journal,
        provenanceBase = provenanceBase,
        recalledIds = recalledIds,
        ownerMessage = ownerMessage,
    )
    val noted = notedFrom(repo, applied, since)
    replyId?.let { MemoryReceipts.post(it, noted) }
    return noted
}
