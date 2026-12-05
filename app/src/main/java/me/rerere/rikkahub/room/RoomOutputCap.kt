package me.rerere.rikkahub.room

import me.rerere.ai.core.ReasoningLevel

/**
 * How long a room reply may run, by its role (audit #3: the host answers in full). It is decided
 * from the wake alone, so it is known before the reply shows: the output cap
 * ([RoomOutputCap.capFor]) and the fold (`roomReplyFolds`) both read it, and a reply that folds is
 * folded from its first word instead of snapping shut when it ends.
 */
enum class RoomReplyLength(
    /** Gets the small chat cap ([RoomOutputCap.CHAT_TOKENS]). */
    val capped: Boolean,
    /** Folds at about eight lines ("Show all"). */
    val folds: Boolean,
) {
    /**
     * As in a 1:1 chat: the member's own cap, never folded. The host, a member he named (or
     * @everyone), a reply to him, a whisper, a raised hand he let in, a team task's plan and
     * answer, a sum-up.
     */
    FULL(capped = false, folds = false),

    /**
     * Runs as long as it needs, folded so the room stays easy to read: a blind wave's answers
     * (everyone at once and nobody leads, so a cap would leave him no full answer), a team step,
     * a panel stance, board work picked up again.
     */
    WORK(capped = false, folds = true),

    /**
     * Side talk: the small cap, folded. Chime-ins, the lead's comeback, the answers to a
     * dissenter's case, hand-offs, open floor, reacts, the standup.
     */
    SIDE(capped = true, folds = true),
    ;

    companion object {
        /** The length of a turn woken for [reason]; null (a 1:1 turn) is [FULL]. */
        fun of(reason: WakeReason?): RoomReplyLength = when (reason) {
            null, WakeReason.HOST, WakeReason.MENTIONED, WakeReason.EVERYONE, WakeReason.REPLY, WakeReason.WHISPER,
            WakeReason.RAISED_HAND, WakeReason.HEAR_OUT, WakeReason.TASK_PLAN, WakeReason.TASK_FINAL, WakeReason.PANEL_SYNTHESIS -> FULL
            WakeReason.WAVE, WakeReason.TASK_WORK, WakeReason.TASK_CHECK, WakeReason.TASK_REVIEW,
            WakeReason.CONTINUED, WakeReason.PANEL_STANCE -> WORK
            WakeReason.CHIME, WakeReason.COMEBACK, WakeReason.HEAR_OUT_REPLY, WakeReason.INVITED, WakeReason.ADDRESSED,
            WakeReason.OPEN_FLOOR, WakeReason.REACT, WakeReason.STANDUP -> SIDE
        }

        /** The same from a message's recorded reason ([WakeReason.wire]); a missing or unknown one is [FULL]. */
        fun ofWire(wire: String?): RoomReplyLength = of(wakeReasonOf(wire))
    }
}

/**
 * Brevity that holds, for side talk only. A chime-in or a hand-off used to rest on "1-3 sentences"
 * in a prompt that sits below a persona which may say "be thorough", with the member's normal
 * output cap; it now gets a small cap. The host, a member he named, a reply to him, a whisper and
 * team work keep the member's own ([RoomReplyLength]): a room never answers worse than a 1:1 chat.
 */
object RoomOutputCap {

    /** About 300 words: room for a few sentences or a short list, never a wall. */
    const val CHAT_TOKENS = 400

    /** Thinking kept on top of the cap when the member's level names no budget (AUTO). */
    const val AUTO_THINKING_TOKENS = 4_000

    private val DETAIL = listOf(
        "in detail", "detailed", "step by step", "step-by-step", "elaborate", "in depth", "in-depth",
        "deep dive", "thorough", "full answer", "long answer", "explain fully",
        "ətraflı", "geniş izah", "подробно", "подробнее", "детально", "развернуто", "развёрнуто",
        "detaylı", "ayrıntılı", "详细",
    )

    /** The owner asked for a long answer: side talk keeps the member's own cap too. */
    fun asksForDetail(ownerText: String): Boolean {
        val text = ownerText.lowercase()
        return DETAIL.any { text.contains(it) }
    }

    /**
     * The output cap for a room turn: [current] (the member's own, null = the provider's) unless
     * the turn is side talk ([RoomReplyLength.capped]) and the owner did not ask for detail. Most
     * providers count thinking against the same cap, so a thinking turn keeps [thinkingBudget] on
     * top: an answer starved of it comes out empty.
     */
    fun capFor(reason: WakeReason?, ownerText: String, current: Int?, thinkingBudget: Int = 0): Int? {
        if (!RoomReplyLength.of(reason).capped || asksForDetail(ownerText)) return current
        val cap = CHAT_TOKENS + thinkingBudget.coerceAtLeast(0)
        return if (current != null && current in 1..cap) current else cap
    }

    /** Thinking a capped turn keeps: none when the model does not think or thinking is off. */
    fun thinkingBudget(modelThinks: Boolean, level: ReasoningLevel): Int = when {
        !modelThinks || !level.isEnabled -> 0
        level.budgetTokens > 0 -> level.budgetTokens
        else -> AUTO_THINKING_TOKENS
    }
}
