package me.rerere.rikkahub.service.chat.turn

import android.util.Log
import kotlinx.coroutines.CancellationException
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.android.Logging
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.failoverAttemptNames
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.model.stampFailedById
import me.rerere.rikkahub.service.AuxJobKind
import me.rerere.rikkahub.service.ChatErrorOrigin
import me.rerere.rikkahub.service.continueModeFor
import me.rerere.rikkahub.service.prepareContinuation
import me.rerere.rikkahub.service.shouldAutoContinueAfterDrop
import me.rerere.rikkahub.service.stampFailedReply
import me.rerere.rikkahub.service.withContinuedUsage

private const val TAG = "ChatService"

/** The end of a turn no retry took over: a failure's mark and card, or a finished reply's save and after-work. */
internal class TurnFinish(
    private val host: TurnHost,
    private val ctx: TurnContext,
    private val ended: EndedAttempt,
    private val turns: TurnRunner,
) {
    private val conversationId = ctx.conversationId
    private val settings = ctx.settings
    private val assistant = ctx.assistant
    private val othersTurn = ctx.othersTurn
    private val continueReplyId = ctx.attempt.continueReplyId
    private val roomTurn = ctx.attempt.roomTurn

    /** [it]: what ended the stream. A Stop goes on to the turn's caller. */
    suspend fun failure(it: Throwable) {
        if (it is CancellationException) throw it
        if (roomTurn != null) {
            // One member failing does not pause the room or touch a peer's message.
            roomTurn.failure = it
            host.updateConversationState(conversationId) { current -> current.stampFailedById(roomTurn.ownLast(current)?.id) }
            host.streamingPersistence.mark(conversationId)
            host.streamingPersistence.persistNow(conversationId)
            // A too-long request the round will compact and retry: no error card for it now.
            val retryComing = roomTurn.overflowRetryPending &&
                me.rerere.rikkahub.service.chat.overflowRetryable(it, roomTurn.ownMessages())
            if (!retryComing) {
                host.addError(
                    it,
                    conversationId,
                    origin = ChatErrorOrigin.REPLY,
                    title = me.rerere.rikkahub.room.RoomText.memberName(
                        assistant.name,
                        host.context.getString(R.string.assistant_page_default_assistant),
                    ),
                )
            }
            Logging.log(TAG, "room member turn failed: $it")
            return
        }
        val failureQueue = host.sessionOf(conversationId)?.messageQueue
        // Whether this failure is what paused the queue (the auto-continue below undoes only that).
        val pausedByThisFailure = failureQueue != null && !failureQueue.state.value.paused
        failureQueue?.pause()

        // 取消 Live Update 通知
        host.notifications.cancelLiveUpdateNotification(conversationId)

        // The reply this turn left half-written says it failed, with Continue and Retry.
        host.updateConversationState(conversationId) { current ->
            stampFailedReply(current, ended.turnStartIds - setOfNotNull(continueReplyId, ctx.attempt.ownReplyId))
        }

        // Persist the in-memory snapshot so the Auto/Pending → Denied transitions
        // GenerationLoop did inside its try/catch (the "generation_failed" recovery
        // path) survive a process restart. Without this, the failure path only
        // updates memory and the persisted DB row keeps the stale Pending state
        // forever — replay would re-run the loop against unrecoverable shape.
        runCatching {
            host.saveLiveState(conversationId)
        }.onFailure { saveErr ->
            Log.w(TAG, "handleMessageComplete: failure-path save failed", saveErr)
        }

        // E5 - a connection that drops after the reply started used to leave it half-written
        // until the owner tapped Continue. Once per reply, a failure that a fresh request can
        // get past (network, stall, overload: not auth, quota, blocked or context-full) picks
        // the reply up where it stopped; a second drop shows the error and the chip as before.
        // It runs here, in this turn's job: Continue would start a new job and cancel this one,
        // ending the turn's ticket on the half reply and leaving the queue paused.
        val halfWritten = host.getConversationFlow(conversationId).value.currentMessages.lastOrNull()
        if (halfWritten != null && shouldAutoContinueAfterDrop(it, halfWritten, host.autoContinuedReplies)) {
            val mode = continueModeFor(halfWritten.stopReason, halfWritten)
            val prepared = mode?.let { prepareContinuation(host.getConversationFlow(conversationId).value, halfWritten.id) }
            if (mode != null && prepared != null) {
                Logging.log(TAG, "handleMessageComplete: stream dropped mid-reply; continuing it once")
                // Undo this failure's pause only: a queue paused before (Stop, an earlier
                // failure) waits for his Resume. Messages kept from before the app closed are
                // held by their mark, which a resume does not touch.
                if (pausedByThisFailure) failureQueue.resume()
                host.saveConversation(conversationId, prepared.conversation)
                var finished = false
                try {
                    turns.run(
                        conversationId,
                        ended.carried.autoContinue(halfWritten.id, mode, host.longTaskDeadline(conversationId)),
                    )
                    finished = true
                } finally {
                    turns.restoreContinuedUsage(conversationId, halfWritten.id, prepared, finished)
                }
                return
            }
        }

        it.printStackTrace()
        val attemptedNames = failoverAttemptNames(ctx.effectiveFailoverChain, ctx.attempt.failoverIndex) { modelId ->
            settings.findModelById(modelId)?.let { m -> m.displayName.ifBlank { m.modelId } }
        }
        host.addError(
            it,
            conversationId,
            origin = ChatErrorOrigin.REPLY,
            title = if (attemptedNames != null) {
                host.context.getString(R.string.error_title_generation_failover, attemptedNames)
            } else {
                host.context.getString(R.string.error_title_generation)
            },
        )
        Logging.log(TAG, "handleMessageComplete: $it")
        Logging.log(TAG, it.stackTraceToString())
    }

    suspend fun success() {
        if (roomTurn != null) {
            // Saved without replacing the live state (peers keep writing); title, extraction
            // and the rest run once for the whole round.
            host.streamingPersistence.mark(conversationId)
            host.streamingPersistence.persistNow(conversationId, updateSearchIndex = true)
            return
        }
        // E1 - a note that came in after the turn's last step was never read: it goes out as an
        // ordinary message, answered next.
        host.takeSteerNotes(conversationId)?.takeIf { it.isNotEmpty() }?.let { leftover ->
            Logging.log(TAG, "handleMessageComplete: ${leftover.size} mid-task note(s) arrived after the last step; sending")
            // His notes give YOLO back; one from the browser keeps the turn the browser's.
            val fromWeb = leftover.any { it.fromWeb }
            host.sendMessage(
                conversationId,
                listOf(UIMessagePart.Text(leftover.joinToString("\n\n") { it.text })),
                ownerTyped = !fromWeb,
                webTurn = fromWeb,
            )
            host.persistQueuedInput(conversationId)
        }
        val finalConversation = host.getConversationFlow(conversationId).value

        host.saveConversation(conversationId, finalConversation)

        // Read now: a sealed run's worker unseals before this job runs.
        val titleSealed = me.rerere.rikkahub.data.ai.tools.HeadlessConversations.isSealed(conversationId)
        host.launchAuxJob(conversationId, AuxJobKind.TITLE) {
            host.aux.generateTitle(conversationId, finalConversation, sealed = titleSealed)
        }

        // Post-turn extraction (gated; best-effort aux job so a slow extraction model
        // never delays the next user turn). Memories AND commitments
        // are extracted in ONE aux call when both gates are on (the two calls used to
        // send the same exchange to the same model twice); single-gate turns keep their
        // dedicated prompt inside extractAfterTurn (the commitment arm keeps its OWN
        // gate, decoupled from the memory toggles). The
        // headless flag is captured at SCHEDULE time: a headless worker unmarks the
        // conversation moments after generation clears, and reading the flag at run
        // time let headless sessions write their content into user memory.
        val extractionHeadless = me.rerere.rikkahub.data.ai.tools.HeadlessConversations
            .isHeadless(conversationId)
        // Someone else's words never become his memories, commitments or continuity, headless
        // mark or not (it lives in memory, so a restart drops it).
        if (!othersTurn) {
            host.launchAuxJob(conversationId, AuxJobKind.EXTRACTION) {
                host.aux.extractAfterTurn(conversationId, assistant, headlessAtSchedule = extractionHeadless)
            }
        }

        // E6 - a reply that did things gets a second look (fast model, tools off); a claim the
        // actions do not back is set straight under it. Headless runs have nobody to read it.
        if (!extractionHeadless) {
            host.launchAuxJob(conversationId, AuxJobKind.TASK_CHECK) {
                host.aux.checkTaskAnswer(conversationId)
            }
        }

        // F11 Companionship: record the interactive turn for the continuity block.
        // Headless runs (cron / sub-agent / external automation) must not grow the
        // relationship stats, so they are skipped outright.
        if (!me.rerere.rikkahub.data.ai.tools.HeadlessConversations.isHeadless(conversationId) && !othersTurn) {
            host.launchAuxJob(conversationId, AuxJobKind.COMPANION) {
                runCatching {
                    host.companionPreferences.recordTurn(assistant.id.toString(), conversationId.toString())
                }.onFailure { Log.w(TAG, "companion recordTurn failed", it) }
            }
        }

        // Ops round - token-budget alert (announced once per crossing; best effort). A re-entered
        // reply's earlier cost is set aside until reenterReply adds it back: it is counted here.
        val budgetView = ctx.attempt.ownReplyId
            ?.let { reply -> finalConversation.withContinuedUsage(reply, ctx.attempt.reenteredUsage) }
            ?: finalConversation
        host.maybeAnnounceBudgetAlert(conversationId, assistant, budgetView)
    }
}
