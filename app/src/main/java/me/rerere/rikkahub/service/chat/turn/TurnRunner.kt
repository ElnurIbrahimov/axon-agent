package me.rerere.rikkahub.service.chat.turn

import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.plus
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.ai.ReflectionPolicy
import me.rerere.rikkahub.data.ai.failoverReasonFor
import me.rerere.rikkahub.data.ai.isContextLimitError
import me.rerere.rikkahub.service.Continuation
import me.rerere.rikkahub.service.TurnAttempt
import me.rerere.rikkahub.service.canFailoverFromTail
import me.rerere.rikkahub.service.compactsChatOn
import me.rerere.rikkahub.service.prepareReentry
import me.rerere.rikkahub.service.regenerateLanded
import me.rerere.rikkahub.service.withContinuedUsage

/** What an attempt left behind, read once when its stream had ended; the steps after it start from this. */
internal class EndedAttempt(
    /** Null: the stream ended by itself. */
    val generationFailure: Throwable?,
    val lastMessage: UIMessage?,
    /** The messages present when this attempt began (a regenerate's old answer among them). */
    val turnStartIds: Set<Uuid>,
    /** A 1:1 regenerate: whether its new version is written; null when neither can be said (regenerateLanded). */
    val regenerate: Boolean?,
    /** What every retry starts from. */
    val carried: TurnAttempt,
    /** An untouched regenerate: its summary ends here, before the reply it replaces. */
    val shrinkEnd: Int?,
) {
    /** Why the app or the provider stopped the reply, when it is one. */
    val forcedStopReason: String? = lastMessage?.takeIf { it.role == MessageRole.ASSISTANT }?.stopReason
}

/**
 * One chat turn (a send, a regenerate, a Continue, a room member's turn), from what it starts with to
 * what is left after it, and the retries that write into its reply again: the order of the steps.
 */
internal class TurnRunner(private val host: TurnHost) {

    private val resolver = TurnResolver(host)

    suspend fun run(
        conversationId: Uuid,
        // Everything this attempt runs with (see TurnAttempt); the retries below derive from it.
        attempt: TurnAttempt,
    ) {
        val progress = TurnProgress()
        // Outside the stream's error handling: no model or a switched-off provider throws to the caller.
        val ctx = resolver.resolve(conversationId, attempt)
        val generationResult = runCatching {
            // Null: refused for an MCP server's name, already reported; nothing after a turn runs for it.
            val history = TurnHistoryLoader(host, ctx).load() ?: return
            val writeBack = TurnWriteBack(host, ctx, history, progress)
            val inputs = TurnInputsBuilder(host, ctx, history).build(writeBack)
            TurnStream(host, ctx, history, inputs, writeBack, progress).collect()
        }

        val generationFailure = generationResult.exceptionOrNull()
        // Deleted mid-reply: nothing below touches the gone chat (each read here opened a new,
        // empty session for it, which an Undo then merged the chat onto). The turn ends as a
        // stopped one, so its caller's after-turn work does not run for it either.
        if (host.deletedConversations.isDeleted(conversationId)) {
            throw (generationFailure as? CancellationException) ?: CancellationException("chat $conversationId was deleted")
        }
        carryOut(ctx, endedAttempt(ctx, progress, generationFailure), progress)
    }

    private fun endedAttempt(ctx: TurnContext, progress: TurnProgress, generationFailure: Throwable?): EndedAttempt {
        val conversationId = ctx.conversationId
        val attempt = ctx.attempt
        val initialConversation = ctx.initialConversation
        val messageRange = attempt.messageRange
        val continueReplyId = attempt.continueReplyId
        val roomTurn = attempt.roomTurn
        // Rooms: the member's own last message, never a peer's.
        // A room's regenerate writes mid-chat: its reply, by id, not the round's last message.
        val lastMessage = host.getConversationFlow(conversationId).value.let { live ->
            when {
                roomTurn != null -> roomTurn.ownLast(live)
                messageRange != null && initialConversation.roomMode.isRoom ->
                    progress.turnReplyId?.let { id -> live.currentMessages.firstOrNull { it.id == id } } ?: live.currentMessages.lastOrNull()
                else -> live.currentMessages.lastOrNull()
            }
        }
        // The messages present when this attempt began (a regenerate's old answer among them).
        val turnStartIds = initialConversation.currentMessages.mapTo(HashSet()) { it.id }
        // A regenerate in a 1:1 chat: true once its new version is written (the chat then ends at
        // that reply), false while the old answer still stands. Null outside a regenerate, in a
        // room (what follows a member's answer can stay in place there), or when neither holds.
        val regenerate = messageRange?.takeIf { !initialConversation.roomMode.isRoom }?.let { range ->
            regenerateLanded(host.getConversationFlow(conversationId).value, range, turnStartIds)
        }
        // Every retry below starts from this: the same turn with its resolved chain, deadline,
        // clock and sealed ids, and no second compaction for a too-long request. A regenerate whose
        // new version is written retries as an ordinary turn on that reply: from the range it
        // would write yet another version without the attempt's tool results and run them again.
        val carried = attempt.forRetries(ctx.effectiveFailoverChain, ctx.turnDeadline, ctx.clock, ctx.sealedForWake)
            .let { if (regenerate == true) it.withoutRange() else it }
            .let { base ->
                // The reply this turn already wrote sits among the retry's input; a Stop during the
                // retry must still mark it as cancelled.
                val own = lastMessage?.takeIf { reply ->
                    reply.role == MessageRole.ASSISTANT &&
                        (reply.id !in turnStartIds || regenerate == true || reply.id == attempt.ownReplyId || reply.id == continueReplyId)
                }?.id
                base.copy(ownReplyId = own)
            }
        // A regenerate that wrote nothing yet: the chat is summarised only up to the reply it
        // replaces (that reply must not be folded into the summary), and the retry keeps its range.
        val shrinkEnd = messageRange?.takeIf { regenerate == false }?.let { it.endInclusive + 1 }
        return EndedAttempt(generationFailure, lastMessage, turnStartIds, regenerate, carried, shrinkEnd)
    }

    /**
     * Does what [decideNext] says until the turn is over: a retry that ran, a failure shown, a reply
     * finished. After a step that came to nothing, or that brought news, it asks again.
     */
    private suspend fun carryOut(ctx: TurnContext, ended: EndedAttempt, progress: TurnProgress) {
        val retries = TurnRetries(host, ctx, ended, progress, this)
        val finish = TurnFinish(host, ctx, ended, this)
        var facts = factsOf(ctx, ended, progress)
        while (true) {
            when (val next = decideNext(facts)) {
                TurnNext.ShrinkAndRetry -> {
                    if (retries.shrinkAndRetry()) return
                    facts = facts.copy(shrinkFailed = true)
                }
                is TurnNext.SwitchModel -> return retries.switchModel(next)
                TurnNext.Reflect -> facts = facts.copy(reflection = retries.reflect())
                is TurnNext.RetryWithGuidance -> return retries.retryWithGuidance(next)
                TurnNext.Settle -> facts = facts.copy(settled = true, resumeId = retries.settle())
                is TurnNext.ResumeReply -> return retries.resumeReply(next)
                TurnNext.Fail -> return finish.failure(checkNotNull(ended.generationFailure))
                TurnNext.Finish -> return finish.success()
            }
        }
    }

    /** The facts as they stand when the stream has ended: snapshots and pure rules, and one mark (headless). */
    private fun factsOf(ctx: TurnContext, ended: EndedAttempt, progress: TurnProgress): TurnFacts {
        val attempt = ctx.attempt
        val settings = ctx.settings
        val messageRange = attempt.messageRange
        val roomTurn = attempt.roomTurn
        val generationFailure = ended.generationFailure
        val lastMessage = ended.lastMessage
        val nextIndex = attempt.failoverIndex + 1
        // A tool round normally ends with an ASSISTANT message containing executed
        // tool calls. That message is still a valid point for a context-limit retry:
        // compact the conversation and retry after the tool results have been stored.
        val canRetryAfterContextLimit =
            lastMessage?.role != MessageRole.ASSISTANT ||
                lastMessage.getTools().any { it.isExecuted }
        return TurnFacts(
            failed = generationFailure != null,
            cancelled = generationFailure is CancellationException,
            roomMember = roomTurn != null,
            contextLimit = generationFailure != null && generationFailure.isContextLimitError(),
            mayShrink = attempt.allowContextRetry &&
                (messageRange == null || ended.regenerate != null) &&
                settings.enableAutoCompaction &&
                // A chat on the phone without a compression model off it gets no summary, so the same
                // request is not sent again.
                compactsChatOn(settings, ctx.model) &&
                // Nothing written by an untouched regenerate can be duplicated by its retry.
                (ended.shrinkEnd != null || canRetryAfterContextLimit),
            // Only fail over when the failed attempt did not leave an
            // unfinished assistant tail: re-entering generation would merge the next model's
            // answer into the partial prefix (the context-limit retry above refuses the same
            // shape via canRetryAfterContextLimit).
            tailAllowsFailover = canFailoverFromTail(lastMessage, progress.lastStepStart),
            failoverReason = generationFailure?.let { failoverReasonFor(it) },
            nextFallback = nextIndex.takeIf { ctx.effectiveFailoverChain.getOrNull(it) != null },
            // The headless mark is read last, only for a stop that would be reflected on.
            mayReflect = roomTurn == null &&
                generationFailure == null &&
                lastMessage != null &&
                ReflectionPolicy.shouldReflect(
                    stopReason = ended.forcedStopReason,
                    enabled = settings.enableReflectionRetry,
                    depth = attempt.reflectionDepth,
                ) &&
                !me.rerere.rikkahub.data.ai.tools.HeadlessConversations.isHeadless(ctx.conversationId),
        )
    }

    /**
     * Writes into [replyId] again, a reply this turn already wrote: the approval resume, the
     * reflection retry, the context-limit retry, a failover and the resume after a dropped
     * connection. As Continue does, its usage and steps are set aside and added back after the run
     * however it ends (the run's totals would replace them), and a stop the app forced on it is
     * cleared (a retry that finishes must not read "Stopped early"). The attempt owns the reply, so
     * a Stop marks it cancelled and a failure marks it failed. A room member's turn, or no reply
     * ([replyId] null or no longer shown), runs [attempt] as it is.
     */
    suspend fun reenterReply(conversationId: Uuid, replyId: Uuid?, attempt: TurnAttempt) {
        if (replyId == null || attempt.roomTurn != null) {
            run(conversationId, attempt)
            return
        }
        var prepared: Continuation? = null
        host.updateConversationState(conversationId) { current ->
            prepareReentry(current, replyId).also { prepared = it }?.conversation ?: current
        }
        val setAside = prepared ?: return run(conversationId, attempt)
        var finished = false
        try {
            // An outer re-entry's set-aside cost stays counted in this one too.
            val reentered = listOfNotNull(attempt.reenteredUsage, setAside.priorUsage).reduceOrNull { a, b -> a + b }
            run(conversationId, attempt.copy(ownReplyId = replyId, reenteredUsage = reentered))
            finished = true
        } finally {
            restoreContinuedUsage(conversationId, replyId, setAside, finished)
        }
    }

    /**
     * Puts back the usage and steps a Continue or a re-entry set aside, even when the turn was
     * stopped or failed: otherwise every earlier round's cost on the reply would be lost. A
     * continuation that [finished] is saved as settled; one that threw is saved as a live reply, so
     * a reply it never wrote to (its stop mark already cleared for the continuation) is saved
     * "interrupted".
     */
    suspend fun restoreContinuedUsage(
        conversationId: Uuid,
        replyId: Uuid,
        prepared: Continuation,
        finished: Boolean,
    ) = kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
        // Deleted mid-turn: writing here would open a new, empty session for the gone chat.
        if (host.deletedConversations.isDeleted(conversationId)) return@withContext
        host.updateConversationState(conversationId) { it.withContinuedUsage(replyId, prepared.priorUsage, prepared.priorSteps) }
        if (finished) host.saveSettledState(conversationId) else host.saveLiveState(conversationId)
    }
}
