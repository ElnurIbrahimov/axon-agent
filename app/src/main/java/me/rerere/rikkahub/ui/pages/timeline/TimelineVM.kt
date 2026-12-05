package me.rerere.rikkahub.ui.pages.timeline

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.timeline.TimelineEvent
import me.rerere.rikkahub.data.timeline.TimelineKind
import me.rerere.rikkahub.data.timeline.TimelineRepository
import me.rerere.rikkahub.data.timeline.TimelineTarget
import me.rerere.rikkahub.data.timeline.queryRemainder
import me.rerere.rikkahub.utils.UiState

/**
 * SOTA plan 1.2 - backs the Life Timeline page: loads the merged recent-events stream
 * and holds the active kind filter. Read-only; refresh is explicit.
 */
class TimelineVM(
    private val repository: TimelineRepository,
    private val memoryRepository: MemoryRepository,
    private val settingsStore: SettingsStore,
) : ViewModel() {

    val state = MutableStateFlow<UiState<List<TimelineEvent>>>(UiState.Loading)
    val filter = MutableStateFlow<TimelineKind?>(null)

    /** Free text / natural time phrase; the page derives the range and text filter. */
    val query = MutableStateFlow("")

    /** SOTA plan 1.4 - semantic recall arm: memory hits for the free-text part of the query. */
    val semanticHits = MutableStateFlow<List<TimelineEvent>>(emptyList())

    init {
        load()
        viewModelScope.launch {
            query.debounce(SEMANTIC_DEBOUNCE_MS).collect { raw ->
                val text = queryRemainder(raw).trim()
                if (text.length < MIN_SEMANTIC_QUERY) {
                    semanticHits.value = emptyList()
                } else {
                    val assistantId = settingsStore.settingsFlow.first().getCurrentAssistant().id.toString()
                    semanticHits.value = runCatching {
                        memoryRepository.searchForTool(assistantId, text, SEMANTIC_LIMIT).map { memory ->
                            TimelineEvent(
                                id = "memory:${memory.id}",
                                kind = TimelineKind.MEMORY,
                                title = TimelineEvent.snippetOf(memory.content, 80),
                                snippet = "",
                                timestampMs = memory.updatedAt ?: memory.createdAt ?: 0L,
                                target = memory.sourceConversationId
                                    ?.let { TimelineTarget.Chat(it) }
                                    ?: TimelineTarget.Memory,
                            )
                        }
                    }.getOrDefault(emptyList())
                }
            }
        }
    }

    fun load() {
        viewModelScope.launch(Dispatchers.IO) {
            state.value = UiState.Loading
            runCatching { repository.recent() }
                .onSuccess { state.value = UiState.Success(it) }
                .onFailure { state.value = UiState.Error(it) }
        }
    }

    companion object {
        const val SEMANTIC_DEBOUNCE_MS = 300L
        const val MIN_SEMANTIC_QUERY = 3
        const val SEMANTIC_LIMIT = 10
    }
}
