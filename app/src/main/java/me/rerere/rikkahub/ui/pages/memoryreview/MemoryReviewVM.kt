package me.rerere.rikkahub.ui.pages.memoryreview

import android.app.Application
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.ai.memory.ReviewPick
import me.rerere.rikkahub.data.ai.memory.WeeklyMemoryReview
import me.rerere.rikkahub.data.ai.memory.weeklyReviewPicks
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.datastore.loadedSettings
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.data.repository.MemoryRepository

/** The memory pool the current assistant reads: its own, or the shared one. */
internal fun memoryReviewScope(settings: Settings): String {
    val assistant = settings.getCurrentAssistant()
    return if (assistant.useGlobalMemory) MemoryRepository.GLOBAL_MEMORY_ID else assistant.id.toString()
}

/** Backs the weekly "What I know about you" check: Keep, Edit or Forget each card. */
class MemoryReviewVM(
    private val app: Application,
    private val memories: MemoryRepository,
    private val settingsStore: SettingsStore,
    private val commitments: me.rerere.rikkahub.data.commitments.CommitmentStore,
) : ViewModel() {
    private val _picks = MutableStateFlow<List<ReviewPick>?>(null)
    val picks: StateFlow<List<ReviewPick>?> = _picks.asStateFlow()

    /** T3 - the week's look back also lists the oldest open loops with no date. */
    val stillOpen: StateFlow<List<me.rerere.rikkahub.data.db.entity.CommitmentEntity>> = commitments.allFlow
        .map { me.rerere.rikkahub.ui.pages.today.stillOpen(it) }
        .stateIn(viewModelScope, kotlinx.coroutines.flow.SharingStarted.WhileSubscribed(5_000), emptyList())

    fun markDone(id: String) {
        viewModelScope.launch { commitments.setStatus(id, me.rerere.rikkahub.data.commitments.CommitmentStatus.DONE) }
    }

    fun snoozeTomorrow(id: String) {
        viewModelScope.launch { commitments.snooze(id, me.rerere.rikkahub.ui.pages.commitments.CommitmentsVM.dueMs(daysFromNow = 1)) }
    }

    fun setDate(id: String, daysFromNow: Long) {
        viewModelScope.launch { commitments.setDue(id, me.rerere.rikkahub.ui.pages.commitments.CommitmentsVM.dueMs(daysFromNow)) }
    }

    private val _twoPeople = MutableStateFlow<List<String>>(emptyList())
    /** M4 - names whose memories may be about two different people ("Same Kamran?"). */
    val twoPeople: StateFlow<List<String>> = _twoPeople.asStateFlow()

    private var scope: String? = null
    private val forgottenEntityIds = mutableMapOf<Int, List<Long>>()

    init {
        viewModelScope.launch(Dispatchers.IO) {
            // The real settings, not the start-up placeholder: its default assistant would point
            // the cards (and Edit / Forget) at the wrong memory pool.
            val pool = memoryReviewScope(loadedSettings(settingsStore.settingsFlow)).also { scope = it }
            val rows = runCatching { memories.getMemoriesOfAssistant(pool) }
                .onFailure { Log.w(TAG, "memory review: load failed", it) }
                .getOrNull()
            if (rows == null) {
                // A failed read is not "nothing to check": leave the week open.
                _picks.value = emptyList()
                return@launch
            }
            // Null = the scan could not run (no embedding model): no conflict cards then.
            val conflicts = runCatching { memories.findSuspectedConflicts(pool) }
                .onFailure { Log.w(TAG, "memory review: conflict scan failed", it) }
                .getOrNull()
                .orEmpty()
                .flatMap { listOf(it.older.id, it.newer.id) }
                .toSet()
            // Likely duplicates are only ever suggested; the card's Merge is the owner's call.
            val duplicates = runCatching { memories.suggestDuplicates(pool) }
                .onFailure { Log.w(TAG, "memory review: duplicate scan failed", it) }
                .getOrNull()
                .orEmpty()
            // A failed hypercorrection probe only suggests a pin; he answers it here.
            val pins = runCatching { memories.pinSuggestions(pool) }
                .onFailure { Log.w(TAG, "memory review: pin suggestions unreadable", it) }
                .getOrDefault(emptySet())
            val picked = weeklyReviewPicks(rows, conflicts, System.currentTimeMillis(), duplicates, pinSuggestions = pins)
            _twoPeople.value = runCatching { namesThatMayBeTwo(pool) }
                .onFailure { Log.w(TAG, "memory review: same-name check failed", it) }
                .getOrDefault(emptyList())
            _picks.value = picked
            if (picked.isEmpty()) WeeklyMemoryReview.markDone(app)
        }
    }

    /** M4 - names whose memories may be about two different people. */
    private suspend fun namesThatMayBeTwo(pool: String): List<String> =
        memories.entitiesOfAssistant(pool).filter { entity ->
            me.rerere.rikkahub.data.ai.memory.entityAmbiguous(entity.type, memories.memoriesForEntity(entity.id).map { it.content })
        }.map { it.name }

    fun keep(pick: ReviewPick) = act(pick) {
        memories.markReviewed(pick.memory.id)
        // "Still true" on an outdated card: the owner settled it, so the warning comes off.
        if (pick.reason == me.rerere.rikkahub.data.ai.memory.ReviewReason.OUTDATED) memories.setSuspectStale(pick.memory.id, false)
        // "Keep both" on a duplicate card: the pair is checked, so it is not offered again soon.
        pick.other?.let { memories.markReviewed(it.id) }
        // Plan 1.6 - Keep / Still true is his confirmation (a duplicate's "Keep both" says they
        // differ, not that they are true). Logged, never failing the card.
        if (pick.reason != me.rerere.rikkahub.data.ai.memory.ReviewReason.DUPLICATE) {
            me.rerere.rikkahub.data.ai.memory.belief.OwnerEvidence.confirmed(memories, pick.memory.id)
        }
    }

    /** Pin card: [pin] pins the memory; "Not pinned" keeps it as it is and the probe does not ask again. */
    fun answerPin(pick: ReviewPick, pin: Boolean) = act(pick) {
        memories.answerPinSuggestion(pick.memory.id, pin, scopeId = scope)
        memories.markReviewed(pick.memory.id)
    }

    /** Duplicate card: this memory goes into the newer one (its tags join; it lands in Recently deleted). */
    fun merge(pick: ReviewPick) = act(pick) {
        val other = pick.other ?: return@act
        val pool = scope ?: return@act
        check(memories.mergeDuplicate(removeId = pick.memory.id, keepId = other.id, scopeId = pool)) {
            "merge of #${pick.memory.id} into #${other.id} did not happen"
        }
    }

    fun edit(pick: ReviewPick, text: String) = act(pick) {
        memories.updateContent(
            id = pick.memory.id,
            content = text.trim(),
            scopeId = scope,
            reason = "review",
            provenance = me.rerere.rikkahub.data.ai.memory.belief.Provenance(
                me.rerere.rikkahub.data.ai.memory.belief.BeliefSource.OWNER,
            ),
        )
        memories.markReviewed(pick.memory.id)
        if (text.trim() != pick.memory.content) {
            me.rerere.rikkahub.data.ai.memory.belief.OwnerEvidence.edited(memories, pick.memory.id, pick.memory.content)
        }
    }

    fun forget(pick: ReviewPick) = act(pick) {
        val linked = runCatching { memories.entityIdsForMemory(pick.memory.id) }
            .onFailure { Log.w(TAG, "memory review: entity link capture failed", it) }
            .getOrDefault(emptyList())
        if (memories.deleteMemory(id = pick.memory.id, scopeId = scope)) {
            forgottenEntityIds[pick.memory.id] = linked
        }
    }

    /** Brings a forgotten memory back (new id, same trail); it does not return to the cards. */
    fun undoForget(memory: AssistantMemory) {
        val pool = scope ?: return
        viewModelScope.launch {
            runCatching {
                memories.restoreDeleted(pool, memory, entityIds = forgottenEntityIds.remove(memory.id).orEmpty())
            }.onFailure { Log.w(TAG, "memory review: undo failed", it) }
        }
    }

    /** Ends this week's review, cards left or not. */
    fun finish() = WeeklyMemoryReview.markDone(app)

    private fun act(pick: ReviewPick, block: suspend () -> Unit) {
        viewModelScope.launch {
            val ok = runCatching { block() }
                .onFailure { Log.w(TAG, "memory review: action failed for ${pick.memory.id}", it) }
                .isSuccess
            if (!ok) return@launch
            _picks.update { list -> list?.filterNot { it.memory.id == pick.memory.id } }
            if (_picks.value?.isEmpty() == true) WeeklyMemoryReview.markDone(app)
        }
    }

    private companion object {
        const val TAG = "MemoryReviewVM"
    }
}
