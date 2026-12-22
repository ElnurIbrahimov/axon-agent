package me.rerere.rikkahub.service.chat.turn

import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.finishReasoningOn
import me.rerere.rikkahub.service.withReasoningFinished
import me.rerere.rikkahub.service.withRoomStopMark
import me.rerere.rikkahub.service.withStopMark

/** The moment the stream ends, however it ends: the last words, the stop mark, the save, the notices. */
internal class TurnEnd(
    private val host: TurnHost,
    private val ctx: TurnContext,
    private val history: TurnHistory,
    private val writeBack: TurnWriteBack,
    private val progress: TurnProgress,
) {
    private val conversationId = ctx.conversationId
    private val settings = ctx.settings
    private val senderName = ctx.senderName
    private val continueReplyId = ctx.attempt.continueReplyId
    private val roomTurn = ctx.attempt.roomTurn

    /** Runs inside the stream's onCompletion: [completionCause] is null when it ended by itself. */
    suspend fun onStreamEnd(completionCause: Throwable?) {
        // The turn is over: the phone is free for the next agent.
        me.rerere.rikkahub.data.ai.tools.DeviceLock.release(
            me.rerere.rikkahub.data.ai.tools.DeviceLock.keyOf(conversationId, ctx.attempt.speakerAssistantId),
        )
        me.rerere.rikkahub.data.ai.tools.DeviceLock.release(
            me.rerere.rikkahub.data.ai.tools.DeviceLock.keyOf(conversationId, null),
        )
        writeBack.cancelTrailingFlush()
        // Deleted mid-reply: its session is gone and stays gone. Writing the tail here made
        // a new, empty session for the deleted chat, which an Undo then merged it onto. Its
        // task and the task's shell grants end with it, so an Undo brings back neither.
        if (host.deletedConversations.isDeleted(conversationId)) {
            host.notifications.cancelLiveUpdateNotification(conversationId)
            host.endLongTask(conversationId)
            return
        }
        // Flush the coalesced tail before anything below reads the
        // conversation (the fallback rebuild + persistence must see the last chunk).
        writeBack.applyStreamedMessages()
        if (roomTurn != null) {
            // A room member closes only its own reasoning (a peer may still be thinking);
            // notifications, grants and the unread dot are the round's.
            host.updateConversationState(conversationId) { it.finishReasoningOn(roomTurn.ownIds()) }
            // A member stopped mid-reply is marked stopped on its OWN message (never a
            // peer's): it used to return before any stop mark and read as a finished
            // answer, with no Continue.
            if (completionCause is CancellationException) {
                host.updateConversationState(conversationId) { withRoomStopMark(it, roomTurn.ownIds()) }
            }
            host.streamingPersistence.mark(conversationId)
            withContext(NonCancellable) {
                host.streamingPersistence.persistNow(conversationId, updateSearchIndex = true)
            }
            return
        }
        // 取消 Live Update 通知
        host.notifications.cancelLiveUpdateNotification(conversationId)

        // 可能被取消了，或者意外结束，兜底更新. Only nodes with reasoning still open are
        // copied: the rest keep their identity, so the chat does not redraw at the finish.
        val live = host.getConversationFlow(conversationId).value
        val finished = live.copy(
            messageNodes = live.messageNodes.withReasoningFinished(),
            updateAt = Instant.now()
        )
        // A Stop marks this turn's reply "cancelled" here. The loop cannot: a cancelled
        // flow refuses any further emission, so the stopped reply would be saved with no
        // stop mark and read as a finished answer.
        val updatedConversation = if (completionCause is CancellationException) {
            withStopMark(
                finished,
                history.messagesForGeneration.mapTo(HashSet()) { it.id },
                continueReplyId ?: ctx.attempt.ownReplyId,
                replyId = progress.turnReplyId ?: continueReplyId ?: ctx.attempt.ownReplyId,
            )
        } else {
            finished
        }
        host.mutations.updateConversation(conversationId, updatedConversation)
        // The stream may end because it is waiting for approval, because the user
        // stopped it, or because transport failed. All three cases must leave the latest
        // partial assistant message and tool calls on disk.
        host.streamingPersistence.mark(conversationId)
        // onCompletion also runs for cancellation. Keep this final write alive after a
        // user presses Stop so a cancelled job cannot discard its last partial chunk.
        withContext(NonCancellable) {
            host.streamingPersistence.persistNow(conversationId, updateSearchIndex = true)
        }
        // A shell tool's "Allow for this task" ends with the task: once nothing waits for
        // an answer (done, stopped or failed), the next command asks again. A long task's
        // rounds are one task; its own end (or its stopping on its own) ends the grant.
        val waitsForAnswer = updatedConversation.currentMessages.any { message ->
            message.parts.any { it is UIMessagePart.Tool && it.isPending }
        }
        if (me.rerere.rikkahub.service.chat.shellGrantsEndWithTurn(waitsForAnswer, inLongTask = conversationId in host.longTasks.value)) {
            me.rerere.rikkahub.data.ai.tools.ToolApprovalAllowList.endTurn(conversationId)
        }
        if (waitsForAnswer && !updatedConversation.isEphemeral &&
            // Only an owner's own chat: a cron, sub-agent or workflow "user" message is not his.
            !me.rerere.rikkahub.data.ai.tools.HeadlessConversations.isHeadless(conversationId)
        ) {
            // A shell call waiting for the owner gets a plain-words check on its card.
            val messages = updatedConversation.currentMessages
            messages.flatMap { it.parts }.filterIsInstance<UIMessagePart.Tool>()
                .filter { it.isPending && it.toolName in me.rerere.rikkahub.data.ai.tools.ShellApprovalText.TOOLS }
                .forEach { pending ->
                    host.appScope.launch(Dispatchers.IO) { host.aux.checkShellIntent(conversationId, messages, pending) }
                }
        }

        // A Pending tool is an intentional pause, not a completed response. Surface the
        // approval request when the UI is backgrounded so the foreground-service chip
        // disappearing is not mistaken for the turn finishing. Transport failures and
        // cancellation are reported by their existing error paths and must not emit a
        // misleading completion notification here.
        if (
            completionCause == null &&
            !host.isForeground.value &&
            settings.displaySetting.enableNotificationOnMessageGeneration
        ) {
            val pendingTool = updatedConversation.currentMessages
                .asReversed()
                .asSequence()
                .flatMap { it.parts.asReversed().asSequence() }
                .filterIsInstance<UIMessagePart.Tool>()
                .firstOrNull { it.isPending }
            if (pendingTool != null) {
                host.notifications.sendToolApprovalRequiredNotification(
                    conversationId = conversationId,
                    senderName = senderName,
                    pendingTool = pendingTool,
                )
            } else {
                host.notifications.sendGenerationDoneNotification(conversationId, senderName)
            }
        }
        // The sidebar's unread dot: a finished reply nobody is looking at is unread.
        if (completionCause == null && !waitsForAnswer && !updatedConversation.isEphemeral &&
            !me.rerere.rikkahub.data.ai.tools.HeadlessConversations.isHeadless(conversationId)
        ) {
            val read = host.isForeground.value && conversationId in host.conversationsOnScreen
            host.appScope.launch(Dispatchers.IO) {
                runCatching { host.conversationRepo.markReplyDone(conversationId, read) }
                    .onFailure { android.util.Log.w("ChatService", "unread mark failed", it) }
            }
        }
    }
}
