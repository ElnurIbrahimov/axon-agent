package me.rerere.rikkahub.service.chat.turn

import android.util.Log
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import me.rerere.ai.core.MessageRole
import me.rerere.common.android.Logging
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.ReflectionPolicy
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.service.AuxJobKind
import me.rerere.rikkahub.service.endsInCutCalls
import me.rerere.rikkahub.service.replyToResume

private const val TAG = "ChatService"

/** What each choice in [TurnNext] that is not the turn's end does; most write into its reply again. */
internal class TurnRetries(
    private val host: TurnHost,
    private val ctx: TurnContext,
    private val ended: EndedAttempt,
    private val progress: TurnProgress,
    private val turns: TurnRunner,
) {
    private val conversationId = ctx.conversationId
    private val settings = ctx.settings
    private val assistant = ctx.assistant
    private val model = ctx.model
    private val othersTurn = ctx.othersTurn
    private val resumeAttempt = ctx.attempt.resumeAttempt
    private val roomTurn = ctx.attempt.roomTurn
    private val shrinkEnd = ended.shrinkEnd
    private val carried = ended.carried

    /** True when the turn ran again; false when no summary came of it. */
    suspend fun shrinkAndRetry(): Boolean {
        // Some providers omit context_length metadata or reject requests because their
        // system/tool schema overhead is larger than the local estimate. Force one
        // compaction pass and retry the same user turn once before surfacing the provider
        // error. The partial-output guard (mayShrink in TurnRunner.factsOf) prevents duplicating
        // an already-streamed assistant response.
        val session = host.getOrCreateSession(conversationId)
        val forcedView = runCatching {
            host.compactionController.prepareMessagesForGeneration(
                conversation = host.getConversationFlow(conversationId).value,
                settings = settings,
                assistant = assistant,
                model = model,
                processingStatus = session.processingStatus,
                force = true,
                compactEntireContext = true,
                endExclusive = shrinkEnd,
            )
        }.onFailure {
            Log.w(TAG, "Context-limit retry compaction failed", it)
        }.getOrNull()
        if (forcedView?.compaction != null) {
            forcedView.newlyCreatedAutoCompaction?.let { compaction ->
                host.getConversationFlow(conversationId).value.currentMessages
                    .let { shown -> if (shrinkEnd != null) shown.take(shrinkEnd) else shown }
                    .lastOrNull { it.role == MessageRole.ASSISTANT }
                    ?.let { sourceMessage ->
                        host.compactionController.attachAutomaticCompactionPresentation(
                            conversationId = conversationId,
                            messageId = sourceMessage.id,
                            compaction = compaction,
                        )
                    }
                // Memory SOTA program - durable facts from the fresh summary.
                val distillHeadless = me.rerere.rikkahub.data.ai.tools.HeadlessConversations
                    .isHeadless(conversationId)
                // Not from a chat someone else is in (their words).
                if (!othersTurn) host.launchAuxJob(conversationId, AuxJobKind.COMPACTION_DISTILL) {
                    host.aux.distillMemoriesFromCompaction(
                        conversationId,
                        assistant,
                        compaction.summary,
                        headlessAtSchedule = distillHeadless,
                    )
                }
            }
            // Everything rides along: the one-shot overrides, the member and its wake, a
            // Continue of the same reply, and the failover, reflection and resume state. An
            // untouched regenerate keeps its range and picks the new summary up from it.
            turns.reenterReply(conversationId, carried.ownReplyId, carried)
            return true
        }
        return false
    }

    // Wire-up round - cross-provider failover: when the attempt failed with a
    // failover-eligible error and the chain has a next model, retry the whole turn on
    // it. Runs AFTER the context-limit compaction retry (an in-place compaction is
    // preferred over switching models) and recurses at most chain-length times.
    suspend fun switchModel(choice: TurnNext.SwitchModel) {
        val reason = choice.reason
        val nextIndex = choice.index
        val nextModelId = ctx.effectiveFailoverChain[nextIndex]
        val nextName = settings.findModelById(nextModelId)?.let { next ->
            next.displayName.ifBlank { next.modelId }
        } ?: nextModelId.toString()
        host.getOrCreateSession(conversationId).processingStatus.value =
            host.context.getString(R.string.chat_page_failover_switched, nextName, reason)
        Logging.log(TAG, "failover ($reason): switching to $nextName (chain index $nextIndex)")
        // The same member, wake, range (until a regenerate's new version is written), step
        // limit, reflection state and resume count: a new model restarts none of them.
        turns.reenterReply(conversationId, carried.ownReplyId, carried.onFallback(nextIndex))
    }

    // SOTA round C - reflection retry (plan->act->reflect, phase 1b). A turn that
    // force-ended on max_steps / loop_guard gets ONE fast-model reflection: guidance
    // re-runs the turn once with a bounded budget; give-up keeps the honest stop and
    // explains why on the message. turn_budget is excluded - the wall-clock cap is
    // already the budget.
    suspend fun reflect(): ReflectionPolicy.Outcome {
        val lastMessage = checkNotNull(ended.lastMessage)
        // The loop may have reflected already, to decide whether the stop gets its wrap-up.
        val outcome = progress.reflectedDuringTurn
            ?: host.reflectOnMessages(conversationId, ended.forcedStopReason.orEmpty(), host.getConversationFlow(conversationId).value.currentMessages)
        if (outcome is ReflectionPolicy.Outcome.GiveUp) {
            host.attachReflectionAnnotation(
                conversationId = conversationId,
                messageId = lastMessage.id,
                gaveUp = true,
                note = outcome.reason,
            )
        }
        return outcome
    }

    suspend fun retryWithGuidance(choice: TurnNext.RetryWithGuidance) {
        val lastMessage = checkNotNull(ended.lastMessage)
        host.attachReflectionAnnotation(
            conversationId = conversationId,
            messageId = lastMessage.id,
            gaveUp = false,
            note = choice.note,
        )
        // Stays on the model that got this far, spends from the same budget and keeps
        // the resume count.
        turns.reenterReply(conversationId, carried.ownReplyId, carried.afterReflection(choice.note))
    }

    /** Clears the retries' status; returns the reply a dropped connection left to pick up, if any. */
    fun settle(): Uuid? {
        // Retry status is transient. Clear it before surfacing the final result so a failed
        // stream does not leave the conversation stuck on “retrying” after the error card appears.
        if (roomTurn != null) roomTurn.processingStatus.value = null
        else host.getOrCreateSession(conversationId).processingStatus.value = null

        // A connection that dropped after the reply started is picked up where it stopped, a cut call included.
        val dropped = ended.generationFailure
        if (roomTurn == null && dropped != null && dropped !is CancellationException) {
            // A reply an approval resume or a retry re-entered is this turn's too.
            val resumeId = replyToResume(dropped, host.getConversationFlow(conversationId).value, ended.turnStartIds, resumeAttempt, ctx.attempt.continueReplyId ?: ctx.attempt.ownReplyId)
            return resumeId
        }
        return null
    }

    suspend fun resumeReply(choice: TurnNext.ResumeReply) {
        val dropped = ended.generationFailure
        val resumeId = choice.replyId
        Log.w(TAG, "handleMessageComplete: connection dropped; resuming reply $resumeId (try ${resumeAttempt + 1})", dropped)
        host.getOrCreateSession(conversationId).processingStatus.value =
            host.context.getString(R.string.chat_resume_after_drop)
        // The resume stays on the model that dropped (not the chain's first) and keeps
        // the reflection state, so it cannot restart the failover or reflection budget.
        // What the reply already cost stays on it, a Stop during the resume included.
        // A reply that stopped inside a tool call is asked again: there is no text to go on from.
        val cutCall = host.getConversationFlow(conversationId).value.currentMessages.any { it.id == resumeId && it.endsInCutCalls() }
        turns.reenterReply(conversationId, resumeId, if (cutCall) carried.afterCutCall() else carried.resumeReply(resumeId))
    }
}
