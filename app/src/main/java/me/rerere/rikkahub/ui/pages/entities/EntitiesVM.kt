package me.rerere.rikkahub.ui.pages.entities

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.ai.memory.entityAmbiguous
import me.rerere.rikkahub.data.ai.memory.entityRoles
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.db.entity.MemoryEntityRow
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.data.repository.MemoryRepository

/**
 * People & things: the entities extracted from memories, and one page per person (M7f) - its
 * summary, upcoming dates, facts with their dates and the chats they came from. A name that may be
 * two people (M4) can be confirmed as one, split, or merged with another entry of the same name.
 *
 * The scope mirrors memory writes exactly: global-memory assistants read the shared __global__
 * scope, everyone else reads their own - so the list always matches what the extractor linked.
 */
class EntitiesVM(
    private val settingsStore: SettingsStore,
    private val memoryRepository: MemoryRepository,
) : ViewModel() {

    data class UiState(
        val loading: Boolean = true,
        val entities: List<MemoryEntityRow> = emptyList(),
        /** Entity ids that may be two people (M4). */
        val ambiguous: Set<Long> = emptySet(),
        /** Per entity: how many memories name it and when the newest was written (the row's meta line). */
        val stats: Map<Long, EntityStats> = emptyMap(),
        val selected: MemoryEntityRow? = null,
        val memories: List<AssistantMemory> = emptyList(),
        val memoriesLoading: Boolean = false,
        /** The relationships the selected name's memories give it. */
        val roles: Set<String> = emptySet(),
        /** Other entries that share the selected name ("Kamran (2)"). */
        val sameName: List<MemoryEntityRow> = emptyList(),
        /** Split mode: the memories the owner picked to move to another person. */
        val splitting: Boolean = false,
        val picked: Set<Int> = emptySet(),
    )

    private val _state = MutableStateFlow(UiState())
    val state = _state.asStateFlow()

    init {
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            val assistant = runCatching { settingsStore.settingsFlow.first().getCurrentAssistant() }
                .onFailure { Log.w(TAG, "assistant lookup failed", it) }
                .getOrNull()
            if (assistant == null) {
                _state.update { it.copy(loading = false) }
                return@launch
            }
            val assistantId = if (assistant.useGlobalMemory) {
                MemoryRepository.GLOBAL_MEMORY_ID
            } else {
                assistant.id.toString()
            }
            val entities = runCatching { memoryRepository.entitiesOfAssistant(assistantId) }
                .onFailure { Log.w(TAG, "entity list failed", it) }
                .getOrDefault(emptyList())
            // One read per entity serves both the "two people?" check and the row's count and date.
            val stats = HashMap<Long, EntityStats>()
            val ambiguous = entities.filter { entity ->
                runCatching { memoryRepository.memoriesForEntity(entity.id) }
                    .onFailure { Log.w(TAG, "entity check failed (${entity.id})", it) }
                    .getOrNull()
                    ?.let { linked ->
                        stats[entity.id] = entityStats(linked)
                        entityAmbiguous(entity.type, linked.map { it.content })
                    } == true
            }.mapTo(HashSet()) { it.id }
            _state.update { it.copy(loading = false, entities = entities, ambiguous = ambiguous, stats = stats) }
            // A refresh after a split or merge keeps the open person current.
            _state.value.selected?.let { open -> entities.firstOrNull { it.id == open.id }?.let(::select) ?: select(null) }
        }
    }

    /** Opens (or clears, when null) the page of one entity. */
    fun select(entity: MemoryEntityRow?) {
        _state.update {
            it.copy(
                selected = entity,
                memories = emptyList(),
                memoriesLoading = entity != null,
                roles = emptySet(),
                splitting = false,
                picked = emptySet(),
                sameName = entity?.let { open -> sameNameAs(open, it.entities) }.orEmpty(),
            )
        }
        if (entity == null) return
        viewModelScope.launch {
            val memories = runCatching { memoryRepository.memoriesForEntity(entity.id) }
                .onFailure { Log.w(TAG, "entity memories failed", it) }
                .getOrDefault(emptyList())
            _state.update { it.copy(memories = memories, memoriesLoading = false, roles = entityRoles(memories.map { m -> m.content })) }
        }
    }

    /** M4 - every memory of this name is one person. */
    fun confirmSame() = change { entity -> memoryRepository.confirmSamePerson(entity) }

    fun startSplit(on: Boolean) = _state.update { it.copy(splitting = on, picked = emptySet()) }

    fun togglePick(id: Int) = _state.update { state ->
        state.copy(picked = if (id in state.picked) state.picked - id else state.picked + id)
    }

    /** M4 - the picked memories belong to another person of the same name. */
    fun split() {
        val picked = _state.value.picked.toList()
        change { entity -> memoryRepository.splitEntity(entity, picked) }
    }

    /** M4 - [other] is the same person as the open entry: its memories join this one. */
    fun merge(other: MemoryEntityRow) = change { entity -> memoryRepository.mergeEntities(keep = entity, remove = other) }

    private fun change(action: suspend (MemoryEntityRow) -> Unit) {
        val entity = _state.value.selected ?: return
        viewModelScope.launch {
            runCatching { action(entity) }.onFailure { Log.w(TAG, "entity change failed (${entity.id})", it) }
            refresh()
        }
    }

    companion object {
        private const val TAG = "EntitiesVM"
    }
}

/** How often a person comes up: [count] linked memories, the newest written at [lastMentionedAt]. */
data class EntityStats(val count: Int, val lastMentionedAt: Long?)

/** A memory counts as a mention when it was written or last rewritten. */
internal fun entityStats(memories: List<AssistantMemory>): EntityStats = EntityStats(
    count = memories.size,
    lastMentionedAt = memories.mapNotNull { it.updatedAt ?: it.createdAt }.maxOrNull(),
)

/** Other entries of the same name: "kamran", "kamran#2", "kamran#3". */
internal fun sameNameAs(entity: MemoryEntityRow, all: List<MemoryEntityRow>): List<MemoryEntityRow> {
    val base = entity.normalizedName.substringBefore('#')
    return all.filter { it.id != entity.id && it.assistantId == entity.assistantId && it.normalizedName.substringBefore('#') == base }
}
