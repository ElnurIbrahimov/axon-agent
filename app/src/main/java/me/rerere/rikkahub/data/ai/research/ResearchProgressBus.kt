package me.rerere.rikkahub.data.ai.research

import androidx.compose.runtime.compositionLocalOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/**
 * Live research progress for the running chat card.
 *
 * The engine mirrors stages into the run row (Settings -> Research), but the in-chat card
 * only knows the conversation, not the run id. This bus keys by conversation id so the
 * card can show "searching 4 queries - 12s" while the tool part is still empty.
 * Process-scoped; entries are cleared when the tool returns.
 */
object ResearchProgressBus {

    /** [runId] lets the chat card follow the run's live progress (plan, pages, latest sources). */
    data class Entry(val stage: String, val startedAtMs: Long, val runId: String? = null)

    private val _entries = MutableStateFlow<Map<String, Entry>>(emptyMap())
    val entries: StateFlow<Map<String, Entry>> = _entries

    fun report(conversationId: String, stage: String, startedAtMs: Long, runId: String? = null) {
        // The lastAny map had no readers (every consumer goes through
        // [_entries]); deleted rather than kept as a second source of truth.
        _entries.update { it + (conversationId to Entry(stage = stage, startedAtMs = startedAtMs, runId = runId)) }
    }

    fun clear(conversationId: String) {
        _entries.update { it - conversationId }
    }
}

/** Provided at the chat composition root; null when no research run is live. */
val LocalResearchProgress = compositionLocalOf<ResearchProgressBus.Entry?> { null }
