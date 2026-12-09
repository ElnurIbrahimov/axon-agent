package me.rerere.rikkahub.ui.pages.ideas

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.ai.memory.ideas.IdeaMemory
import me.rerere.rikkahub.data.ai.memory.ideas.IdeaOrigins
import me.rerere.rikkahub.data.ai.memory.ideas.IdeaRevival
import me.rerere.rikkahub.data.ai.memory.ideas.IdeaStatus
import me.rerere.rikkahub.data.ai.memory.ideas.IdeaView
import me.rerere.rikkahub.data.ai.memory.ideas.RevivalHit

private const val TAG = "IdeasVM"

/** Revival hits shown on one idea, newest first. */
internal const val MAX_HITS_SHOWN = 3

/** What the Ideas page reads and changes; [AppIdeaSource] is the app's. */
internal interface IdeaSource {
    suspend fun ideas(): List<IdeaView>

    suspend fun setStatus(memoryId: Int, status: String, reason: String?, reviveIf: String?)

    suspend fun watch(memoryId: Int)

    suspend fun unwatch(memoryId: Int)
}

internal class AppIdeaSource(
    private val ideaMemory: IdeaMemory,
    private val revival: IdeaRevival,
) : IdeaSource {
    override suspend fun ideas(): List<IdeaView> = ideaMemory.ideas()

    override suspend fun setStatus(memoryId: Int, status: String, reason: String?, reviveIf: String?) {
        ideaMemory.setStatus(memoryId, status, reason, reviveIf)
    }

    override suspend fun watch(memoryId: Int) {
        if (!revival.watch(memoryId)) Log.w(TAG, "ideas: #$memoryId has no revival condition to watch")
    }

    override suspend fun unwatch(memoryId: Int) {
        if (!revival.unwatch(memoryId)) Log.w(TAG, "ideas: #$memoryId was not watched")
    }
}

/** The page's tabs, in order, and the status each one holds. */
enum class IdeaTab(val status: String) {
    ACTIVE(IdeaStatus.ACTIVE),
    PARKED(IdeaStatus.PARKED),
    ABANDONED(IdeaStatus.ABANDONED),
    REALIZED(IdeaStatus.REALIZED),
    ;

    companion object {
        /** An unknown status counts as active, so no idea silently drops off the page. */
        fun of(status: String): IdeaTab = entries.firstOrNull { it.status == status } ?: ACTIVE
    }
}

/** Where an idea was first said. */
enum class OriginKind { CHAT, JOURNAL, ROOM }

/** "From a chat on 3 Oct" (opens [conversationId]), "From your journal", "From a room". */
data class IdeaOrigin(val kind: OriginKind, val conversationId: String?, val atMs: Long)

/** One card on the page. [depth] 1 = he came back to the idea above it (its first time is depth 0). */
data class IdeaRow(
    val idea: IdeaView,
    val depth: Int,
    val origin: IdeaOrigin?,
    val hits: List<RevivalHit>,
    val watching: Boolean,
) {
    /** What would revive it, shown while it waits (parked or dropped); kept but not shown once active or done. */
    val reviveIf: String?
        get() = idea.reviveIf?.takeIf { it.isNotBlank() && (idea.status == IdeaStatus.PARKED || idea.status == IdeaStatus.ABANDONED) }

    /**
     * "Watch for this": a parked idea with a revival condition (research runs are checked against
     * parked ideas only). "Stop watching" is offered whenever it is watched.
     */
    val canWatch: Boolean get() = watching || (idea.status == IdeaStatus.PARKED && !idea.reviveIf.isNullOrBlank())
}

/** One tab: its cards (each idea, then the times he came back to it), and how many ideas it holds. */
data class IdeaGroup(val tab: IdeaTab, val rows: List<IdeaRow>) {
    val count: Int get() = rows.count { it.depth == 0 }
}

data class IdeasState(
    val loading: Boolean = true,
    val error: Boolean = false,
    /** Every tab in page order, empty ones included. */
    val groups: List<IdeaGroup> = IdeaTab.entries.map { IdeaGroup(it, emptyList()) },
) {
    val isEmpty: Boolean get() = groups.all { it.rows.isEmpty() }
}

/**
 * Memory plan Batch 3 - his ideas by where they stand: active, parked, dropped, realized. An idea
 * he came back to sits under its first time, and the whole line lives in the tab of its newest
 * turn. Park asks why and what would make it viable; Drop asks why.
 */
class IdeasVM internal constructor(
    private val source: IdeaSource,
    /** Where loads and changes run: the IO pool in the app, the test's own threads in IdeasVMTest. */
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {

    constructor(ideaMemory: IdeaMemory, ideaRevival: IdeaRevival) : this(AppIdeaSource(ideaMemory, ideaRevival))

    private val _state = MutableStateFlow(IdeasState())
    val state: StateFlow<IdeasState> = _state.asStateFlow()

    // Above init: the load init starts can run on an IO thread before the constructor reaches
    // anything declared after it, and a lock not yet set is a crash (synchronized on null).
    private val loadLock = Any()
    private var newestLoad = 0L

    init {
        load()
    }

    fun load() {
        viewModelScope.launch(io) { reload() }
    }

    /**
     * Park: [why] it waits, and [reviveIf] what would make it viable. The field starts with the
     * condition already set, so a field he empties clears it ("" clears, as setStatus reads it).
     */
    fun park(idea: IdeaView, why: String, reviveIf: String) =
        change(idea.memoryId, IdeaStatus.PARKED, why.cleaned(), reviveIf.trim())

    /** Drop: [why]; a revival condition already set is kept. */
    fun abandon(idea: IdeaView, why: String) =
        change(idea.memoryId, IdeaStatus.ABANDONED, why.cleaned(), null)

    fun revive(idea: IdeaView) =
        change(idea.memoryId, IdeaStatus.ACTIVE, null, null)

    fun markRealized(idea: IdeaView) =
        change(idea.memoryId, IdeaStatus.REALIZED, null, null)

    /** "Watch for this": a research watch on the revival condition. */
    fun watch(idea: IdeaView) = setWatching(idea.memoryId, true)

    fun unwatch(idea: IdeaView) = setWatching(idea.memoryId, false)

    /**
     * Only a parked idea is checked against new research; an idea that leaves "parked" stops its
     * weekly watch inside IdeaMemory.setStatus, so the page only sets the status.
     */
    private fun change(memoryId: Int, status: String, reason: String?, reviveIf: String?) {
        viewModelScope.launch(io) {
            quietly("status $status (#$memoryId)") { source.setStatus(memoryId, status, reason, reviveIf) }
            reload()
        }
    }

    /** Shown at once; the reload after it shows what was actually saved. */
    private fun setWatching(memoryId: Int, on: Boolean) {
        _state.update { state ->
            state.copy(
                groups = state.groups.map { group ->
                    group.copy(rows = group.rows.map { if (it.idea.memoryId == memoryId) it.copy(watching = on) else it })
                },
            )
        }
        viewModelScope.launch(io) {
            quietly("${if (on) "watch" else "unwatch"} (#$memoryId)") {
                if (on) source.watch(memoryId) else source.unwatch(memoryId)
            }
            reload()
        }
    }

    /**
     * Quick changes each start a reload, on IO threads that can finish out of order: only the
     * newest reload is shown, so one that read before a later change cannot undo it.
     */
    private suspend fun reload() {
        val turn = synchronized(loadLock) { ++newestLoad }
        val ideas = quietly("ideas") { source.ideas() }
        val groups = ideas?.let { groupIdeas(it) }
        synchronized(loadLock) {
            if (turn != newestLoad) return
            if (groups == null) {
                _state.update { it.copy(loading = false, error = true) }
            } else {
                _state.value = IdeasState(loading = false, error = false, groups = groups)
            }
        }
    }

    private suspend fun <T> quietly(what: String, block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "ideas: $what failed", e)
        null
    }
}

private fun String.cleaned(): String? = trim().takeIf { it.isNotEmpty() }

/**
 * The ideas by tab. Ideas linked by [IdeaView.parentMemoryId] form one line: its first idea, then
 * every later return in date order, one step in. A line lives in the tab of its newest idea (where
 * it stands now) and counts once there; lines with the most recent turn come first.
 */
internal fun groupIdeas(all: List<IdeaView>): List<IdeaGroup> {
    // One card per idea: the page keys its cards by memory id.
    val ideas = all.distinctBy { it.memoryId }
    val byId = ideas.associateBy { it.memoryId }
    val byDate = compareBy<IdeaView> { it.createdAt }.thenBy { it.memoryId }
    val lines = ideas.groupBy { rootOf(it, byId).memoryId }.map { (rootId, members) ->
        listOf(byId.getValue(rootId)) + members.filter { it.memoryId != rootId }.sortedWith(byDate)
    }
    val byTab = lines
        .map { line -> line to line.maxWith(byDate) }
        .sortedWith(compareByDescending<Pair<List<IdeaView>, IdeaView>> { it.second.createdAt }.thenByDescending { it.second.memoryId })
        .groupBy({ IdeaTab.of(it.second.status) }, { it.first })
    return IdeaTab.entries.map { tab ->
        val rows = byTab[tab].orEmpty().flatMap { line ->
            line.mapIndexed { index, idea -> ideaRow(idea, depth = if (index == 0) 0 else 1) }
        }
        IdeaGroup(tab, rows)
    }
}

/**
 * The first idea of [idea]'s line: up the parent links while the parent is a known idea. A loop
 * (bad data) resolves to its earliest idea, whichever idea the walk started from.
 */
private fun rootOf(idea: IdeaView, byId: Map<Int, IdeaView>): IdeaView {
    val path = mutableListOf(idea)
    var current = idea
    while (true) {
        val parent = current.parentMemoryId?.let { byId[it] } ?: return current
        val seenAt = path.indexOfFirst { it.memoryId == parent.memoryId }
        if (seenAt >= 0) {
            return path.subList(seenAt, path.size).minWith(compareBy<IdeaView> { it.createdAt }.thenBy { it.memoryId })
        }
        path += parent
        current = parent
    }
}

private fun ideaRow(idea: IdeaView, depth: Int) = IdeaRow(
    idea = idea,
    depth = depth,
    origin = ideaOrigin(idea.originType, idea.originRef, idea.createdAt),
    hits = idea.revivalHits.sortedByDescending { it.atMs }.take(MAX_HITS_SHOWN),
    watching = !idea.watchQuestion.isNullOrBlank(),
)

/**
 * The origin chip: a journal page (its ref is the page's day, nothing to open as a chat), a room
 * or a chat by its conversation. Any other origin with a conversation reads as that chat; with
 * none it has no chip.
 */
internal fun ideaOrigin(type: String, ref: String?, atMs: Long): IdeaOrigin? {
    val conversation = ref?.trim()?.takeIf { it.isNotEmpty() }
    return when (type.trim().lowercase()) {
        IdeaOrigins.JOURNAL -> IdeaOrigin(OriginKind.JOURNAL, null, atMs)
        IdeaOrigins.ROOM -> IdeaOrigin(OriginKind.ROOM, conversation, atMs)
        IdeaOrigins.CHAT -> IdeaOrigin(OriginKind.CHAT, conversation, atMs)
        else -> conversation?.let { IdeaOrigin(OriginKind.CHAT, it, atMs) }
    }
}
