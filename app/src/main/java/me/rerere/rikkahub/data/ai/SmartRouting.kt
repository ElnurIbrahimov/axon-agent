package me.rerere.rikkahub.data.ai

import kotlin.uuid.Uuid

/**
 * SOTA plan 6.2 - heuristic task classification for opt-in "smart routing".
 *
 * Pure module: no settings, provider or Android dependencies; the caller resolves the
 * configured model ids. Routing is ONE-SHOT per turn and default-off - a short
 * conversational message may ride the fast model, while code-heavy or long/analytical
 * requests keep the configured chat model.
 */
internal enum class TaskKind { CONVERSATIONAL, CODE, DEEP }

internal object SmartRouting {

    /** A message is "conversational" only when it is short AND has no task markers. */
    const val CONVERSATIONAL_MAX_CHARS = 220
    const val CONVERSATIONAL_MAX_WORDS = 36

    /** Symbol markers (checked against the raw text). */
    private val SYMBOL_MARKERS = listOf("```", "`", "==", "!=", "->", "=>", "</")

    /** Word/fragment markers (checked against the lowercased text). */
    private val CODE_WORD_MARKERS = listOf(
        "fun ", "def ", "import ", "class ", "return ", "public ", "private ", "void ",
        "curl ", "npm ", "git ", "docker ", "kubectl ", "const ", "val ", "var ",
        "select ",
    )

    /** Analytical/multi-step markers (lowercased). */
    private val DEEP_MARKERS = listOf(
        "analy", "compare", "design", "plan", "strateg", "research", "refactor",
        "debug", "step by step", "architect", "optimi", "prove ", "explain why",
        "in detail", "trade-off", "tradeoff", "review ",
    )

    fun classify(text: String): TaskKind {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return TaskKind.CONVERSATIONAL
        if (SYMBOL_MARKERS.any { it in trimmed }) return TaskKind.CODE
        val lower = trimmed.lowercase()
        if (CODE_WORD_MARKERS.any { it in lower }) return TaskKind.CODE
        if (DEEP_MARKERS.any { it in lower }) return TaskKind.DEEP
        val words = trimmed.split(Regex("\\s+")).count { it.isNotBlank() }
        if (trimmed.length > CONVERSATIONAL_MAX_CHARS || words > CONVERSATIONAL_MAX_WORDS) {
            return TaskKind.DEEP
        }
        return TaskKind.CONVERSATIONAL
    }

    /**
     * The fast-model override for one turn, or null to keep the configured model.
     * Null when: no fast model configured, it IS the current model, or the task is not
     * conversational. Never throws.
     */
    fun routeToFastModel(text: String, currentModelId: Uuid?, fastModelId: Uuid?, contextChars: Int = 0): Uuid? {
        if (fastModelId == null) return null
        if (currentModelId == fastModelId) return null
        // E8 - a long chat stays on its model: the fast model's prompt cache is cold for it, so
        // re-reading the whole history there costs more than the cheaper model saves.
        if (contextChars > LARGE_CONTEXT_CHARS) return null
        return if (classify(text) == TaskKind.CONVERSATIONAL) fastModelId else null
    }

    /** About 16K tokens of history: past this a model switch re-reads more than it saves. */
    const val LARGE_CONTEXT_CHARS = 64_000
}
