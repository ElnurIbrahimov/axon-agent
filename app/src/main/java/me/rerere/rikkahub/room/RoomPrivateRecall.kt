package me.rerere.rikkahub.room

import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.rikkahub.data.model.AssistantMemory

/**
 * Rooms: what a member knows about the owner that its colleagues don't. These are memories from
 * its OWN pool that matched the owner's message (the shared pool is read by everyone, so it is no
 * edge). The member's turn lists them, the pick prefers members that have some, and the reply
 * records them, so the chat can say where the knowledge came from ("from Rex's memory").
 *
 * The record rides the reply's [UIMessageAnnotation.RecalledMemory] as one extra signal code,
 * `room_private:<ids>`. Recall-signal readers drop it (its head is not a memory id), so nothing
 * outside rooms changes and the `:ai` annotation needs no new field.
 */
object RoomPrivateRecall {

    /** At most this many lines in a member's turn. */
    const val MAX_LINES = 3

    /** Each line is cut to this many characters. */
    const val LINE_MAX = 120

    /** The signal code that marks a reply's private memories. */
    const val SIGNAL_PREFIX = "room_private:"

    private val WHITESPACE = Regex("\\s+")

    /**
     * The member's private hits among its own recalled memories: not pinned (those ride every
     * turn whatever was asked) and not a stand-in (shown because nothing matched).
     */
    fun hits(own: List<AssistantMemory>, isStandIn: (Int) -> Boolean = { false }): List<AssistantMemory> =
        own.filter { !it.pinned && it.content.isNotBlank() && !isStandIn(it.id) }

    /** The hits a turn shows: the first [MAX_LINES], one per distinct text. */
    fun forCue(hits: List<AssistantMemory>): List<AssistantMemory> =
        hits.distinctBy { normalise(it.content).lowercase() }.take(MAX_LINES)

    /** The lines of the member's turn, one per memory, each short. */
    fun lines(memories: List<AssistantMemory>): List<String> =
        memories.map { clip(normalise(it.content)) }.filter { it.isNotEmpty() }

    /**
     * [message] marked as drawing on the private memories [ids]: merged into its recall record
     * (added when it has none). Idempotent: marking again with the same ids changes nothing.
     */
    fun mark(message: UIMessage, ids: Collection<Int>): UIMessage {
        val unique = ids.distinct()
        if (unique.isEmpty()) return message
        val code = SIGNAL_PREFIX + unique.sorted().joinToString(",")
        val existing = message.annotations.filterIsInstance<UIMessageAnnotation.RecalledMemory>().firstOrNull()
        if (existing == null) {
            val added = UIMessageAnnotation.RecalledMemory(ids = unique, count = unique.size, signals = listOf(code))
            return message.copy(annotations = message.annotations + added)
        }
        if (code in existing.signals && existing.ids.containsAll(unique)) return message
        val merged = (existing.ids + unique).distinct()
        val updated = existing.copy(
            ids = merged,
            count = merged.size,
            signals = existing.signals.filterNot { it.startsWith(SIGNAL_PREFIX) } + code,
        )
        return message.copy(annotations = message.annotations.map { if (it === existing) updated else it })
    }

    /** The private memory ids [message] drew on; empty when it drew on none. */
    fun ids(message: UIMessage): List<Int> =
        message.annotations.asSequence()
            .filterIsInstance<UIMessageAnnotation.RecalledMemory>()
            .flatMap { it.signals.asSequence() }
            .firstOrNull { it.startsWith(SIGNAL_PREFIX) }
            ?.removePrefix(SIGNAL_PREFIX)
            ?.split(',')
            ?.mapNotNull { it.trim().toIntOrNull() }
            .orEmpty()

    private fun normalise(text: String): String = text.replace(WHITESPACE, " ").trim()

    private fun clip(text: String): String {
        if (text.length <= LINE_MAX) return text
        val head = text.take(LINE_MAX - 1)
        val cut = head.lastIndexOf(' ')
        return (if (cut >= LINE_MAX / 2) head.take(cut) else head).trimEnd(',', ';', ' ') + "…"
    }
}

/**
 * How many of its own memories a room reply drew on, for a "from Rex's memory" chip; 0 = none
 * (also every 1:1 reply).
 */
fun privateRecallCount(message: UIMessage): Int = RoomPrivateRecall.ids(message).size
