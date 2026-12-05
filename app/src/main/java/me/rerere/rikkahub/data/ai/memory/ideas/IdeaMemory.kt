package me.rerere.rikkahub.data.ai.memory.ideas

import android.util.Log
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.rikkahub.data.ai.memory.IDEA_KIND
import me.rerere.rikkahub.data.ai.memory.anchorsConflict
import me.rerere.rikkahub.data.ai.memory.belief.BeliefSource
import me.rerere.rikkahub.data.ai.memory.belief.Provenance
import me.rerere.rikkahub.data.ai.memory.memoryAnchorsOf
import me.rerere.rikkahub.data.ai.memory.memoryKindOf
import me.rerere.rikkahub.data.ai.memory.parseIsoDay
import me.rerere.rikkahub.data.db.dao.BeliefDao
import me.rerere.rikkahub.data.db.dao.ConversationDAO
import me.rerere.rikkahub.data.db.entity.MemoryIdeaEntity
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.memoryLexicalOverlap
import me.rerere.rikkahub.room.RoomMode

private const val TAG = "IdeaMemory"

/**
 * Memory plan 3.4 - his ideas as first-class memories. An idea is a memory row (kind "idea") plus
 * a memory_idea row: its status (active, parked, abandoned, realized), why, what would revive it,
 * where it was first heard, and the older idea it re-invents. A re-invention is LINKED to the
 * older idea, never merged into it: both rows stay, and the receipt tells him when he had it first.
 */
class IdeaMemory(
    private val beliefDao: BeliefDao,
    private val memoryRepository: MemoryRepository,
    /** The chat an idea was heard in (title, room or not); null when gone or unknown. */
    private val chatOf: suspend (conversationId: String) -> IdeaChat? = { null },
    private val clock: () -> Long = System::currentTimeMillis,
    private val zone: ZoneId = ZoneId.systemDefault(),
) {

    /** The research watches of "Watch for this"; bound by the app ([bindWatcher]), null in tests that do not. */
    @Volatile
    private var watcher: IdeaWatcher? = null

    fun bindWatcher(watcher: IdeaWatcher) {
        this.watcher = watcher
    }

    companion object {
        /** Cosine at or above which a new idea re-invents an older one (both with vectors of the current model). */
        const val REINVENTION_COSINE = 0.80

        /** Word overlap at or above which a new idea re-invents an older one, when vectors cannot say. */
        const val REINVENTION_LEXICAL = 0.45

        /** meta_json key: the memory id of the idea this one re-invents. */
        internal const val REINVENTED_OF_KEY = "reinvented_of"

        private const val ID_CHUNK = 500

        /** How [IdeaMemory] finds an idea's chat, over the conversation table. */
        fun chatLookup(dao: ConversationDAO): suspend (String) -> IdeaChat? = { id ->
            dao.getConversationById(id)?.let { IdeaChat(it.title, RoomMode.fromWire(it.roomMode).isRoom) }
        }
    }

    /**
     * Memory [memoryId] is (or still is) one of his ideas. A new idea is linked to the oldest older
     * idea it re-invents (see [REINVENTION_COSINE], [REINVENTION_LEXICAL]; never across a different
     * date, number, name or negation). For an idea already recorded only the life changes: its
     * status when [statusExplicit] (a re-mention without a status leaves a parked idea parked), and
     * the why / revive-if when given; where it came from and its link stay.
     */
    suspend fun record(
        memoryId: Int,
        status: String,
        why: String?,
        reviveIf: String?,
        originType: String,
        originRef: String?,
        statusExplicit: Boolean = true,
    ) {
        val now = clock()
        val wanted = IdeaStatus.of(status) ?: IdeaStatus.ACTIVE
        val existing = beliefDao.getIdea(memoryId)
        if (existing != null) {
            val nextStatus = if (statusExplicit) wanted else existing.status
            val changed = nextStatus != existing.status
            beliefDao.upsertIdea(
                withoutStaleWatch(
                    existing,
                    existing.copy(
                        status = nextStatus,
                        statusReason = clean(why) ?: if (changed) null else existing.statusReason,
                        revivalCondition = clean(reviveIf) ?: existing.revivalCondition,
                        updatedAt = now,
                    ),
                ),
            )
            return
        }
        val memory = memoriesOf(listOf(memoryId))[memoryId]
        if (memory == null) {
            Log.w(TAG, "idea not recorded: memory #$memoryId is gone")
            return
        }
        if (memoryKindOf(memory.tags) == null) memoryRepository.setKind(memoryId, IDEA_KIND)
        val parent = olderMatch(memory.content, exclude = memoryId)
        beliefDao.upsertIdea(
            MemoryIdeaEntity(
                memoryId = memoryId,
                status = wanted,
                statusReason = clean(why),
                originType = originType,
                originRef = originRef,
                parentMemoryId = parent?.memoryId,
                revivalCondition = clean(reviveIf),
                metaJson = parent?.let { JsonObject(mapOf(REINVENTED_OF_KEY to JsonPrimitive(it.memoryId))).toString() },
                createdAt = now,
                updatedAt = now,
            ),
        )
        if (parent != null) Log.i(TAG, "idea #$memoryId re-invents #${parent.memoryId} (linked, not merged)")
    }

    /**
     * His own change of an idea's life (Park, Abandon, Revive, Realized). [reason] null with the same
     * status keeps the old reason; [reviveIf] null keeps the condition, blank clears it.
     */
    suspend fun setStatus(memoryId: Int, status: String, reason: String?, reviveIf: String?) {
        val wanted = IdeaStatus.of(status)
        if (wanted == null) {
            Log.w(TAG, "unknown idea status '$status' for #$memoryId")
            return
        }
        val row = beliefDao.getIdea(memoryId)
        if (row == null) {
            Log.w(TAG, "status not set: #$memoryId is not an idea")
            return
        }
        beliefDao.upsertIdea(
            withoutStaleWatch(
                row,
                row.copy(
                    status = wanted,
                    statusReason = if (reason == null && wanted == row.status) row.statusReason else clean(reason),
                    revivalCondition = if (reviveIf == null) row.revivalCondition else clean(reviveIf),
                    updatedAt = clock(),
                ),
            ),
        )
    }

    /**
     * Only a parked idea is checked against new research, so an idea that is not parked any more
     * (revived from chat, the Today card or the Ideas page; dropped; realized) stops its weekly
     * research watch: [after] loses its watch question. A watch that cannot be stopped is kept.
     */
    private suspend fun withoutStaleWatch(before: MemoryIdeaEntity, after: MemoryIdeaEntity): MemoryIdeaEntity {
        val question = before.watchQuestion ?: return after
        if (after.status == IdeaStatus.PARKED) return after
        return if (unwatch(question, before.memoryId)) after.copy(watchQuestion = null) else after
    }

    /**
     * The idea of [memoryId] is gone (its memory deleted, or gone for good): its research watch
     * stops. Never throws: it runs after a delete that already happened.
     */
    suspend fun stopWatching(memoryId: Int) {
        try {
            val row = beliefDao.getIdea(memoryId) ?: return
            val question = row.watchQuestion ?: return
            if (unwatch(question, memoryId)) beliefDao.upsertIdea(row.copy(watchQuestion = null, updatedAt = clock()))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "watch for deleted idea #$memoryId not cleared", e)
        }
    }

    /** True when the watch on [question] was stopped; a failure (or no watcher bound) is logged. */
    private suspend fun unwatch(question: String, memoryId: Int): Boolean {
        val bound = watcher
        if (bound == null) {
            Log.w(TAG, "watch for idea #$memoryId not stopped: no watcher bound")
            return false
        }
        return try {
            bound.unwatch(question)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "watch for idea #$memoryId not stopped", e)
            false
        }
    }

    /** His ideas (of [status], or all), newest first; ideas whose memory was deleted are left out. */
    suspend fun ideas(status: String? = null): List<IdeaView> {
        val rows = if (status == null) {
            beliefDao.allIdeas()
        } else {
            beliefDao.ideasByStatus(IdeaStatus.of(status) ?: return emptyList())
        }
        if (rows.isEmpty()) return emptyList()
        val memories = memoriesOf(rows.map { it.memoryId })
        return rows.mapNotNull { row -> memories[row.memoryId]?.let { viewOf(row, it.content) } }
            .sortedByDescending { it.createdAt }
    }

    /** One idea, or null when it is not an idea or its memory is gone. */
    suspend fun idea(memoryId: Int): IdeaView? {
        val row = beliefDao.getIdea(memoryId) ?: return null
        val memory = memoriesOf(listOf(memoryId))[memoryId] ?: return null
        return viewOf(row, memory.content)
    }

    /** The older idea [memoryId] re-invents, or null for an original (or when that idea is gone). */
    suspend fun reinventionOf(memoryId: Int): IdeaView? {
        val parentId = beliefDao.getIdea(memoryId)?.parentMemoryId ?: return null
        return idea(parentId)
    }

    /** What the Noted receipt says when [memoryId] re-invents an older idea; null when it does not. */
    suspend fun reinventionNote(memoryId: Int): ReinventionNote? {
        val older = reinventionOf(memoryId) ?: return null
        val chatTitle = older.originRef
            ?.takeIf { older.originType == IdeaOrigins.CHAT || older.originType == IdeaOrigins.ROOM }
            ?.let { chatSafely(it) }
            ?.title
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        // A page's idea was proposed on the page's day, not the night the page was written.
        val proposedAt = older.originRef
            ?.takeIf { older.originType == IdeaOrigins.JOURNAL }
            ?.let { parseIsoDay(it) }
            ?.atTime(12, 0)?.atZone(zone)?.toInstant()?.toEpochMilli()
            ?: older.createdAt
        return ReinventionNote(
            proposedAtMs = proposedAt,
            chatTitle = chatTitle,
            parkedBecause = older.statusReason?.takeIf { older.status == IdeaStatus.PARKED },
        )
    }

    /** Where an idea from conversation [conversationId] came from: a room or a plain chat. */
    suspend fun chatOriginOf(conversationId: String?): String =
        if (conversationId != null && chatSafely(conversationId)?.isRoom == true) IdeaOrigins.ROOM else IdeaOrigins.CHAT

    /**
     * The ideas of the night's journal page for [date] (yyyy-MM-dd). One that matches an idea already
     * known (the same re-invention test; usually the idea his chat already noted) is skipped, so a
     * page never doubles an idea. Returns how many were recorded.
     */
    suspend fun recordFromPage(pageIdeas: List<PageIdea>, date: String): Int {
        var recorded = 0
        for (idea in pageIdeas) {
            if (olderMatch(idea.statement, exclude = null) != null) continue
            val row = memoryRepository.addMemory(
                MemoryRepository.GLOBAL_MEMORY_ID,
                idea.statement,
                provenance = Provenance(BeliefSource.INFERRED),
            )
            // An exact copy of an idea already stored came back as that row.
            if (beliefDao.getIdea(row.id) != null) continue
            record(row.id, idea.status, why = null, reviveIf = null, originType = IdeaOrigins.JOURNAL, originRef = date)
            recorded++
        }
        return recorded
    }

    /**
     * The oldest idea [text] re-invents: cosine >= [REINVENTION_COSINE] where both have vectors of
     * the current model, else word overlap >= [REINVENTION_LEXICAL]; never when their dates, numbers,
     * names or negation differ ([anchorsConflict]).
     */
    internal suspend fun olderMatch(text: String, exclude: Int?): MemoryIdeaEntity? {
        val candidates = beliefDao.allIdeas().filter { it.memoryId != exclude }
        if (candidates.isEmpty()) return null
        val memories = memoriesOf(candidates.map { it.memoryId })
        val cosines = cosinesTo(text, memories.keys.toList())
        val anchors = memoryAnchorsOf(text)
        return candidates.filter { idea ->
            val older = memories[idea.memoryId] ?: return@filter false
            val similar = cosines?.get(idea.memoryId)?.let { it >= REINVENTION_COSINE }
                ?: (memoryLexicalOverlap(older.content, text) >= REINVENTION_LEXICAL)
            similar && !anchorsConflict(memoryAnchorsOf(older.content), anchors)
        }.minByOrNull { it.createdAt }
    }

    private suspend fun cosinesTo(text: String, ids: List<Int>): Map<Int, Double>? =
        try {
            memoryRepository.cosineToRows(text, ids)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "idea vectors unavailable; comparing words", e)
            null
        }

    private suspend fun chatSafely(conversationId: String): IdeaChat? =
        try {
            chatOf(conversationId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "chat $conversationId could not be read", e)
            null
        }

    private suspend fun memoriesOf(ids: List<Int>): Map<Int, AssistantMemory> =
        ids.distinct().chunked(ID_CHUNK).flatMap { memoryRepository.getByIds(it) }.associateBy { it.id }

    private fun viewOf(row: MemoryIdeaEntity, text: String) = IdeaView(
        memoryId = row.memoryId,
        text = text,
        status = row.status,
        statusReason = row.statusReason,
        reviveIf = row.revivalCondition,
        originType = row.originType,
        originRef = row.originRef,
        parentMemoryId = row.parentMemoryId,
        createdAt = row.createdAt,
        revivalHits = revivalHitsOf(row.revivalHitsJson),
        watchQuestion = row.watchQuestion,
    )

    private fun clean(value: String?): String? =
        value?.trim()?.replace(Regex("\\s+"), " ")?.takeIf { it.isNotEmpty() }?.take(IDEA_NOTE_MAX_CHARS)
}
