package me.rerere.rikkahub.data.ai.local

import java.time.LocalDate
import kotlin.uuid.Uuid

/**
 * What chats on the phone keep between turns, in memory. An app restart empties it, and also the
 * engine's cache, so both start over together.
 *
 *  - Each chat's context block, per (conversation, assistant): its memories, style, recent chats and
 *    the date, built once and sent right after the system prompt, so the engine reads it from its
 *    cache on every later turn instead of reading a new block with each message.
 *  - The context each message carried when it was the newest (the memories new to the chat then),
 *    per (conversation, assistant, message): sent with that message again, so the history the
 *    engine cached reads the same.
 *  - The tools the chat shows its model, ranked once.
 *
 * A block is built again when the engine reads the prompt from the start anyway (a new day,
 * another model, another chat or assistant on the same engine, earlier history that changed: a
 * compaction, an edited message) and when it no longer says what it should: the settings it was
 * built under changed ([Block.settings]: the memory switch, someone else's turn), a memory it
 * carries changed or went (the caller checks [keptStamps]), the first measured speed gave the
 * prefix another size, or the tools the chat shows changed. Rooms keep one block per member, so
 * one member's memories never reach another's prompt. At most [MAX_CHATS] chats and [MAX_TAILS]
 * messages are kept, the least recently used going first.
 */
internal class LocalContextStore(private val today: () -> LocalDate = { LocalDate.now() }) {

    data class Key(val conversationId: Uuid, val assistantId: Uuid)

    /** A chat's block and what it was built for. */
    data class Block(
        val text: String,
        val memoryIds: Set<Int>,
        /** The memories (and the profile) as they were served, by id: see [keptStamps]. */
        val stamps: Map<Int, Int>,
        val toolNames: List<String>?,
        /** The tools the chat could use when [toolNames] were ranked. */
        val availableTools: Set<String>?,
        val modelId: Uuid,
        val day: LocalDate,
        val historyIds: List<Uuid>,
        /** The settings the block was built under (see [begin]). */
        val settings: String,
        /** Whether the budget it was built with came from a measured speed. */
        val measured: Boolean,
        /** The cold prefix it was sized from ([LocalPromptBudget.coldPrefixTokens]): the tools' and the block's shares. */
        val prefixTokens: Int,
    )

    /**
     * The context one message carried: its [recall] (the memories new to the chat then, kept as they
     * were) and the whole [text] it was last sent with.
     */
    class Tail(val recall: String, val text: String, val memoryIds: Set<Int>, val stamps: Map<Int, Int>)

    private val blocks = object : LinkedHashMap<Key, Block>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, Block>): Boolean = size > MAX_CHATS
    }
    private val tails = object : LinkedHashMap<Pair<Key, Uuid>, Tail>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<Key, Uuid>, Tail>): Boolean = size > MAX_TAILS
    }

    /** Per engine, the chat whose prompt it read last: (conversation, assistant, model). */
    private val lastChat = HashMap<String, Triple<Uuid?, Uuid, Uuid>>()

    /** The date a block is built on, and checked against. */
    fun day(): LocalDate = today()

    /**
     * A turn of [assistantId] in [conversationId] on [modelId], run by [engine] (one per on-device
     * runtime), whose request carries the messages [historyIds], under [settings] (what the block's
     * content depends on: the memory switch, someone else's turn, the style...) with a budget
     * [measured] or not, of [prefixTokens] of cold prefix. Returns the chat's block when it still
     * holds, else null: the turn builds a new one. Without a conversation nothing is kept, but the
     * engine still counts as used.
     */
    @Synchronized
    fun begin(
        engine: String,
        conversationId: Uuid?,
        assistantId: Uuid,
        modelId: Uuid,
        historyIds: List<Uuid>,
        settings: String,
        measured: Boolean,
        prefixTokens: Int,
    ): Block? {
        val previous = lastChat.put(engine, Triple(conversationId, assistantId, modelId))
        val key = conversationId?.let { Key(it, assistantId) } ?: return null
        val block = blocks[key] ?: return null
        val valid = block.modelId == modelId &&
            block.day == today() &&
            previous == Triple(conversationId, assistantId, modelId) &&
            block.settings == settings &&
            // The first measured speed re-ranks the tools and resizes the block once, when it gives
            // the prefix another size; later ones change nothing.
            (block.measured || !measured || block.prefixTokens == prefixTokens) &&
            continuesHistory(block.historyIds, historyIds)
        if (!valid) {
            dropLocked(key)
            return null
        }
        // The next turn is checked against this one's history, so a window that drops the oldest
        // messages never loses track of what the block was built over.
        val current = block.copy(historyIds = historyIds, measured = block.measured || measured)
        blocks[key] = current
        return current
    }

    /** Forgets the chat's block and the context its messages carried: the next turn builds them again. */
    @Synchronized
    fun drop(key: Key) = dropLocked(key)

    private fun dropLocked(key: Key) {
        blocks.remove(key)
        tails.keys.removeAll { it.first == key }
    }

    /** Keeps [block] for the chat; the context its messages carried before goes with the old block. */
    @Synchronized
    fun keepBlock(key: Key, block: Block) {
        tails.keys.removeAll { it.first == key }
        blocks[key] = block
    }

    /** The tools the chat shows, ranked again over [available] to the same names: kept with its block. */
    @Synchronized
    fun keepTools(key: Key, names: List<String>, available: Set<String>) {
        blocks[key]?.let { blocks[key] = it.copy(toolNames = names, availableTools = available) }
    }

    @Synchronized
    fun tail(key: Key, messageId: Uuid): Tail? = tails[key to messageId]

    @Synchronized
    fun keepTail(key: Key, messageId: Uuid, tail: Tail) {
        tails[key to messageId] = tail
    }

    /** The memories the chat's block carries. */
    @Synchronized
    fun blockMemoryIds(key: Key): Set<Int> = blocks[key]?.memoryIds.orEmpty()

    /** The memories the context of [messageIds] carries (the earlier messages a request still holds). */
    @Synchronized
    fun tailMemoryIds(key: Key, messageIds: Collection<Uuid>): Set<Int> =
        messageIds.flatMapTo(HashSet()) { tails[key to it]?.memoryIds.orEmpty() }

    /**
     * The stamps the chat's prompt was built with: its block's, and the context of each of
     * [messageIds] (the messages the request carries). A memory deleted, edited or put out of the
     * prompt since stamps differently, and the caller drops the block.
     */
    @Synchronized
    fun keptStamps(key: Key, messageIds: Collection<Uuid>): Map<Int, Int> {
        val stamps = HashMap(blocks[key]?.stamps.orEmpty())
        messageIds.forEach { id -> tails[key to id]?.stamps?.let { stamps.putAll(it) } }
        return stamps
    }

    companion object {
        /** Chats whose blocks are kept. */
        const val MAX_CHATS = 64

        /** Messages whose context is kept, across every chat. */
        const val MAX_TAILS = 512
    }
}

/**
 * Whether a request carrying [now] continues the history a block was built over ([builtOver]): the
 * same messages in the same order, older ones possibly dropped from the front (a message limit), the
 * newest possibly replaced (a regenerated answer, an edited last question), new ones only after
 * them. A new message ahead of kept ones (a compaction summary, an edited earlier message) or none
 * kept at all breaks it: the engine reads the history from there again anyway.
 */
internal fun continuesHistory(builtOver: List<Uuid>, now: List<Uuid>): Boolean {
    if (builtOver.isEmpty()) return true
    val position = builtOver.withIndex().associate { (index, id) -> id to index }
    var kept = 0
    var expected = -1
    for (id in now) {
        val at = position[id] ?: break
        if (expected >= 0 && at != expected) return false
        expected = at + 1
        kept++
    }
    if (kept == 0) return false
    // Past the kept run only new messages may follow.
    return now.drop(kept).none { it in position }
}
