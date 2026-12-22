package me.rerere.rikkahub.service.chat.turn

import kotlin.uuid.Uuid
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.ai.CompactedMessageView
import me.rerere.rikkahub.data.ai.ReflectionPolicy

/**
 * What the loop's list was cut from, and what a compaction in the middle of the turn left out of
 * it. That compaction replaces both, so the stream and the write-back share this one holder and
 * read it at the moment of use, never a copy.
 */
internal class TurnView(var compactedMessageView: CompactedMessageView?) {
    // The older steps a mid-turn compaction folded out of the loop's copy of the reply
    // (ContextCompactionView.foldInFlightReply): the chat keeps them in front.
    var foldedReply: me.rerere.rikkahub.data.ai.FoldedReplyParts? = null
}

/** [this], the loop's copy of the turn, with the steps a compaction folded out of the reply back in front. */
internal fun List<UIMessage>.withFoldedSteps(foldedReply: me.rerere.rikkahub.data.ai.FoldedReplyParts?): List<UIMessage> {
    val folded = foldedReply ?: return this
    return map { message ->
        if (message.id != folded.replyId) return@map message
        // A copy emitted before the fold (still in the stream's buffer) holds them already.
        val whole = message.parts.size >= folded.parts.size &&
            message.parts.subList(0, folded.parts.size) == folded.parts
        if (whole) message else message.copy(parts = folded.parts + message.parts)
    }
}

/** What the stream leaves for the steps after it: one per attempt, written while the reply is written. */
internal class TurnProgress {
    // Where the last model request started; failover judges only what that step wrote.
    var lastStepStart: me.rerere.rikkahub.data.ai.StepStartMark? = null
    // The reflection the loop ran to decide a forced stop's wrap-up; TurnRetries.reflect reuses it.
    var reflectedDuringTurn: ReflectionPolicy.Outcome? = null
    // The newest message this turn wrote (1:1, Regenerate, Continue): set by the write-back.
    var turnReplyId: Uuid? = null
}
