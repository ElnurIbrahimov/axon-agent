package me.rerere.rikkahub.service.chat

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage

/**
 * Regeneration re-runs memory extraction.
 *
 * `handleMessageComplete` is re-entered by the context-limit retry, the failover and the
 * reflection retry, and each re-entry runs the post-turn extraction again. The dedupe inside the
 * repository is exact-normalized plus a 0.85 lexical overlap, so a REWORDED retry does not match
 * the memory the previous attempt stored: the same user turn ends up as two near-identical
 * memories.
 *
 * The marker is keyed on the USER turn, not on the exchange text: the assistant reply is exactly
 * what changes between attempts, so keying on it would not dedupe anything.
 *
 * Bounded and access-ordered so a long-lived process does not keep one entry per conversation
 * forever. Extraction is best-effort, so evicting an entry only risks one extra extraction, never
 * a lost fact.
 */
internal class ExtractionTurnGuard(private val capacity: Int = DEFAULT_CAPACITY) {

    private val lastExtractedUserTurn = object : LinkedHashMap<String, String>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
            size > capacity
    }

    /**
     * True when this conversation's LAST extraction ran for [userMessageId] already - i.e. this is
     * a retry/regenerate of a turn we have seen. Records [userMessageId] otherwise.
     */
    @Synchronized
    fun alreadyExtracted(conversationId: String, userMessageId: String): Boolean {
        val previous = lastExtractedUserTurn[conversationId]
        if (previous == userMessageId) return true
        lastExtractedUserTurn[conversationId] = userMessageId
        return false
    }

    /**
     * What [userTurnId] still needs extracted, recording what it returns. Memories and commitments
     * are tracked apart, so the merged call and the memory-only and commitment-only paths share one
     * guard without blocking each other: a retry after the ledger was switched on still gets its
     * commitments, never a second copy of its memories. A turn without an id is not guarded.
     */
    @Synchronized
    fun pending(conversationId: String, userTurnId: String?, memories: Boolean, commitments: Boolean): TurnExtraction {
        val needMemories = memories && (userTurnId == null || !alreadyExtracted("$conversationId memories", userTurnId))
        val needCommitments =
            commitments && (userTurnId == null || !alreadyExtracted("$conversationId commitments", userTurnId))
        return when {
            needMemories && needCommitments -> TurnExtraction.BOTH
            needMemories -> TurnExtraction.MEMORIES
            needCommitments -> TurnExtraction.COMMITMENTS
            else -> TurnExtraction.NONE
        }
    }

    @Synchronized
    fun size(): Int = lastExtractedUserTurn.size

    internal companion object {
        const val DEFAULT_CAPACITY = 512
    }
}

/**
 * Whether the user turn a post-turn extraction read ([read], its snapshot) is still in the chat
 * ([current]). An edit makes his message a new variant with a new id, a room's regenerate copies it
 * under a new id, and a branch switch takes it away: ops drawn from the old text would store what he
 * took back. Nothing of his read: nothing to check. No messages loaded (a session dropped by
 * Telegram /new, or not loaded yet): nothing says he took it back, so it still applies.
 */
internal fun extractionTurnStillCurrent(read: List<UIMessage>, current: List<UIMessage>): Boolean {
    val turn = read.lastOrNull { it.role == MessageRole.USER }?.id ?: return true
    if (current.isEmpty()) return true
    return current.any { it.id == turn }
}

/** The post-turn extraction a user turn still needs: both in one call, one of them, or none. */
internal enum class TurnExtraction { NONE, MEMORIES, COMMITMENTS, BOTH }
