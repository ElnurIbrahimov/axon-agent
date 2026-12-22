package me.rerere.rikkahub.data.ai.memory

import me.rerere.rikkahub.data.model.AssistantMemory

/** D4 - the mark on a summary row the nightly pass wrote (a kind tag, so the tag cap keeps it). */
internal const val INSIGHT_TAG = KIND_TAG_PREFIX + "insight"

/** D4 - an entity whose summary the owner deleted: the nightly pass does not write it again. */
internal const val NO_INSIGHT_ENTITY_TYPE = "no_insight"

fun isInsightMemory(tags: String?): Boolean =
    tags?.split(',')?.any { it.trim() == INSIGHT_TAG } == true

/**
 * D4 - nightly summaries. For a person, place or project that 3 or more memories mention, the
 * nightly pass writes one memory pulling them together ("About Kamran, overall: ..."), linked to
 * that name so recall finds it next to them. Sources are never changed or deleted; a summary is
 * rewritten only when one of its sources is newer than it, and one the owner deletes stays gone.
 * Deleting a source erases the summary (MemoryRepository.deleteMemory): the next night writes it again
 * from the memories that are left.
 */
object MemoryInsights {

    const val MIN_SOURCES = 3
    const val MAX_PER_NIGHT = 5
    private const val MAX_SOURCES = 12
    private const val SOURCE_MAX = 300
    private const val TEXT_MIN = 20
    private const val TEXT_MAX = 400

    /** One name's memories: its sources (no summary, nothing archived) and its live summary. */
    data class Group(
        val entityId: Long,
        val name: String,
        val sources: List<AssistantMemory>,
        val insight: AssistantMemory?,
        val dismissed: Boolean,
    )

    /** A summary to write: [insightId] is the row to rewrite, null for a new one. */
    data class Job(val name: String, val sources: List<AssistantMemory>, val insightId: Int?)

    private fun timeOf(memory: AssistantMemory): Long = memory.updatedAt ?: memory.createdAt ?: 0L

    /** The summaries due tonight, the names with the most memories first. */
    fun jobs(groups: List<Group>): List<Job> = groups
        .filter { group ->
            group.sources.size >= MIN_SOURCES && when (val insight = group.insight) {
                null -> !group.dismissed
                else -> group.sources.maxOf(::timeOf) > timeOf(insight)
            }
        }
        .sortedByDescending { it.sources.size }
        .map { group ->
            Job(group.name, group.sources.sortedByDescending(::timeOf).take(MAX_SOURCES), group.insight?.id)
        }

    fun prompt(name: String, sources: List<String>): String = buildString {
        append("These are things an assistant remembers about \"").append(name).append("\" from talking with its user.\n\n")
        sources.forEach { append("- ").append(it.replace('\n', ' ').trim().take(SOURCE_MAX)).append('\n') }
        append("\nWrite one or two sentences that pull them together: the pattern, what matters most, or how ")
        append("they connect. Use only what they say, in the language they are written in. ")
        append("Answer with the sentences only, or NONE if they add up to nothing more than each one says.")
    }

    /** The summary text, or null for NONE, an empty answer, or one too short or too long. */
    fun parse(raw: String): String? {
        val text = raw.trim().trim('"', '\'', '`').trim()
        if (text.equals("NONE", ignoreCase = true) || text.startsWith("NONE", ignoreCase = true)) return null
        return text.replace(Regex("\\s+"), " ").takeIf { it.length in TEXT_MIN..TEXT_MAX }
    }

    fun content(name: String, text: String): String = "About $name, overall: $text"
}
