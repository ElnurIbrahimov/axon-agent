package me.rerere.rikkahub.service.chat.turn

import kotlin.uuid.Uuid
import me.rerere.rikkahub.data.ai.ReflectionPolicy

/** What a turn does after its stream ended. A new kind of retry is a new one of these. */
internal sealed interface TurnNext {
    /** The request was too long: summarise the chat and ask again. */
    data object ShrinkAndRetry : TurnNext

    /** Ask the failover chain's model at [index]; [reason] is shown in the status line. */
    data class SwitchModel(val index: Int, val reason: String) : TurnNext

    /** The app had to stop the turn: a fast model looks at why. */
    data object Reflect : TurnNext

    /** Ask again, with what that look found. */
    data class RetryWithGuidance(val note: String) : TurnNext

    /** None of the retries above: clear their status line, then see whether a reply can be picked up. */
    data object Settle : TurnNext

    /** The connection dropped: write on from where [replyId] stopped. */
    data class ResumeReply(val replyId: Uuid) : TurnNext
    data object Fail : TurnNext
    data object Finish : TurnNext
}

/**
 * Everything the choice depends on; no store, clock or chat is read while choosing. The last facts
 * come in as the steps are taken ([shrinkFailed], [reflection], [settled] with [resumeId]): each is
 * read where the turn has always read it, not up front.
 */
internal data class TurnFacts(
    val failed: Boolean,
    /** It failed because he stopped it. */
    val cancelled: Boolean,
    val roomMember: Boolean,
    /** The provider refused the request as too long. */
    val contextLimit: Boolean,
    val mayShrink: Boolean,
    /** The failed step wrote no words another model's answer would run into. */
    val tailAllowsFailover: Boolean,
    val failoverReason: String?,
    val nextFallback: Int?,
    /** A forced stop he is there to see, not reflected on before in this turn. */
    val mayReflect: Boolean,
    val shrinkFailed: Boolean = false,
    val reflection: ReflectionPolicy.Outcome? = null,
    val settled: Boolean = false,
    /** The reply to pick up; looked for once the turn is [settled]. */
    val resumeId: Uuid? = null,
)

/**
 * Asked again after a step that came to nothing or brought news. The order is the turn's: an
 * in-place summary before another model, and both before a reply is picked up.
 */
internal fun decideNext(f: TurnFacts): TurnNext = when {
    f.failed && !f.roomMember && f.contextLimit && f.mayShrink && !f.shrinkFailed -> TurnNext.ShrinkAndRetry
    f.failed && !f.cancelled && f.tailAllowsFailover && f.failoverReason != null && f.nextFallback != null ->
        TurnNext.SwitchModel(f.nextFallback, f.failoverReason)
    !f.failed && !f.roomMember && f.mayReflect && f.reflection == null -> TurnNext.Reflect
    !f.failed && !f.roomMember && f.reflection is ReflectionPolicy.Outcome.Guidance ->
        TurnNext.RetryWithGuidance(f.reflection.note)
    !f.settled -> TurnNext.Settle
    f.failed && !f.cancelled && !f.roomMember && f.resumeId != null -> TurnNext.ResumeReply(f.resumeId)
    f.failed -> TurnNext.Fail
    else -> TurnNext.Finish
}
