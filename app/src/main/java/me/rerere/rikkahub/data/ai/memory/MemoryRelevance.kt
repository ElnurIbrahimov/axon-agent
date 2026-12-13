package me.rerere.rikkahub.data.ai.memory

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

/**
 * The relevance check (D5): when recall offers several memories for a message, one fast-model
 * call keeps only those that would help answer it. Recall ranks by closeness of meaning and
 * words; this asks whether a memory is actually useful for this message. Pinned memories are
 * never sent: they always stay.
 */
object MemoryRelevance {

    /** Below this many candidates the check costs more than it saves. */
    const val MIN_CANDIDATES = 4

    private const val MESSAGE_MAX = 1_200
    private const val MEMORY_MAX = 240
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun prompt(message: String, candidates: List<Pair<Int, String>>): String = buildString {
        append("A user wrote the message below to their assistant. These are things the assistant ")
        append("remembers about the user. Keep only the memories that would help answer this message, ")
        append("directly or as needed background. Drop the ones that only share a word or a topic.\n\n")
        append("Message:\n").append(message.trim().take(MESSAGE_MAX)).append("\n\nMemories:\n")
        candidates.forEach { (id, content) ->
            append("- [").append(id).append("] ").append(content.replace('\n', ' ').trim().take(MEMORY_MAX)).append('\n')
        }
        append("\nAnswer with JSON only: {\"keep\": [ids]}  (an empty list when none helps)")
    }

    /**
     * What the check has done since the app started: rows kept and dropped by an answer, checks
     * whose answer did not come in time (recall then stays as found), and checks skipped because
     * every candidate was a stand-in. For a debug line; nothing shows them yet.
     */
    object Counts {
        val kept = java.util.concurrent.atomic.AtomicInteger()
        val dropped = java.util.concurrent.atomic.AtomicInteger()
        val timeouts = java.util.concurrent.atomic.AtomicInteger()
        val skippedStandIns = java.util.concurrent.atomic.AtomicInteger()

        fun line(): String =
            "relevance check: kept ${kept.get()}, dropped ${dropped.get()}, timed out ${timeouts.get()}, " +
                "skipped (stand-ins) ${skippedStandIns.get()}"
    }

    /** The ids kept, limited to [offered], or null when the answer cannot be read. */
    fun parse(raw: String, offered: Set<Int>): Set<Int>? {
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        val list = try {
            (json.parseToJsonElement(raw.substring(start, end + 1)) as? JsonObject)?.get("keep") as? JsonArray ?: return null
        } catch (unreadable: IllegalArgumentException) {
            return null
        }
        return list.mapNotNull { element ->
            val primitive = element as? JsonPrimitive ?: return@mapNotNull null
            primitive.intOrNull ?: primitive.content.trim().trim('[', ']').toIntOrNull()
        }.filterTo(HashSet()) { it in offered }
    }
}
