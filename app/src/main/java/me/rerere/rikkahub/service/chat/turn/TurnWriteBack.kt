package me.rerere.rikkahub.service.chat.turn

import kotlin.uuid.Uuid
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.ContextCompactionView
import me.rerere.rikkahub.data.ai.GenerationChunk
import me.rerere.rikkahub.room.wire
import me.rerere.rikkahub.service.StreamStateCoalescer

/** The reply on its way into the chat: one per attempt, and the only writer of its streamed messages. */
internal class TurnWriteBack(
    private val host: TurnHost,
    private val ctx: TurnContext,
    private val history: TurnHistory,
    private val progress: TurnProgress,
) {
    private val conversationId = ctx.conversationId
    private val roomWake = ctx.attempt.roomWake
    private val roomTurn = ctx.attempt.roomTurn
    private val roomTurnStartIds = ctx.roomTurnStartIds

    // Streaming-state coalescer: the per-chunk state merge + UI
    // recomposition runs at most every STREAM_STATE_MIN_INTERVAL_MS instead of per
    // chunk. The trailer is force-flushed for tool breadcrumbs and at completion.
    private val streamCoalescer = StreamStateCoalescer()
    private var pendingStreamedMessages: List<UIMessage>? = null
    // The "started" marks (call id @ start time: a provider can reuse an id across steps) the
    // collector below has saved; the loop waits for its call's here before running a call
    // with side effects (awaitToolStartSaved).
    val savedToolStarts = MutableStateFlow<Set<String>>(emptySet())
    // A chunk held back by the coalescer is applied once the interval passes even if
    // no further chunk arrives (a model pausing to think, a tool starting): it used to
    // wait for the next chunk. The lock keeps the delayed apply and the collector from
    // writing an older list over a newer one.
    private val streamApplyLock = Any()
    private var trailingFlush: Job? = null
    // audit/rooms P2 - attribute the turn to the member that actually spoke. Only rooms
    // pass a speaker, so an ordinary turn keeps writing message JSON with no `speakerId`
    // key at all: nothing about pre-rooms chats changes on disk.
    private val turnSpeaker: Uuid? = ctx.attempt.speakerAssistantId
    // Rooms: the own memories this member's turn listed as what only it knows (set by
    // TurnInputs after recall, before the first chunk). Its reply records them for the chat's
    // "from Rex's memory" chip.
    var roomPrivateIds: List<Int> = emptyList()

    /** Takes the newest chunk: into the chat now, or with the trailing flush. */
    suspend fun take(chunk: GenerationChunk.Messages) {
        // Buffer the newest chunk; the full state merge
        //  runs at most every
        // STREAM_STATE_MIN_INTERVAL_MS instead of per chunk, which also
        // paces the UI recomposition that follows it.
        synchronized(streamApplyLock) { pendingStreamedMessages = chunk.messages }

        // Persist immediately when a tool transitions to "execution
        // started but no output yet" — this writes the executionStartedAt
        // breadcrumb to disk so a process kill mid-execute leaves a clear
        // signal for the next replay (see GenerationLoop.kt's replay
        // safety pass: started + executionStartedAt + empty → Denied
        // interrupted_unknown_outcome). The gate covers Auto
        // tools too: they take the identical mark-then-execute path, and an
        // Auto breadcrumb left to the 500 ms stream snapshot could be lost
        // with the process, making replay re-run a side-effecting call.
        val needsImmediatePersist = chunk.messages.lastOrNull()?.parts?.any { p ->
            p is UIMessagePart.Tool &&
                p.executionStartedAt != null &&
                p.output.isEmpty()
        } ?: false
        if (streamCoalescer.shouldApply(force = needsImmediatePersist)) {
            trailingFlush?.cancel()
            applyStreamedMessages()
        } else if (trailingFlush?.isActive != true) {
            // Waits only until a full interval since the last apply has passed,
            // and counts as an apply itself (one clock, no double apply after it).
            val waitMs = streamCoalescer.trailingDelayMs()
            trailingFlush = host.appScope.launch {
                kotlinx.coroutines.delay(waitMs)
                streamCoalescer.markApplied()
                applyStreamedMessages()
            }
        }
        // Only marks: the save (at most twice a second, the last state included
        // after a pause) runs on the persistence writer, so this collector never
        // waits on a Room transaction while text is arriving.
        host.streamingPersistence.mark(conversationId)
        if (needsImmediatePersist) {
            host.streamingPersistence.persistNow(conversationId)
            val started = chunk.messages.lastOrNull()?.getTools().orEmpty()
                .filter { it.executionStartedAt != null && it.output.isEmpty() }
                .map { "${it.toolCallId}@${it.executionStartedAt}" }
            savedToolStarts.update { it + started }
        }
    }

    /** The stream ended: what the flush still held is applied by the caller. */
    fun cancelTrailingFlush() {
        trailingFlush?.cancel()
    }

    fun applyStreamedMessages(): Unit = synchronized(streamApplyLock) {
        val raw = (pendingStreamedMessages ?: return).withFoldedSteps(history.view.foldedReply)
        pendingStreamedMessages = null
        // A chunk landing after a delete would open a new session for the gone chat.
        if (host.deletedConversations.isDeleted(conversationId)) return
        // Rooms: each new message of this wake records why its member spoke.
        val turnTag = roomWake?.let { wake ->
            me.rerere.ai.ui.UIMessageAnnotation.RoomTurn(
                reason = wake.reason.wire,
                addressedBy = wake.addressedBy?.toString(),
            )
        }
        val privateIds = roomPrivateIds
        val replyIndex = if (turnSpeaker == null || privateIds.isEmpty()) {
            -1
        } else {
            raw.indexOfLast {
                it.role == MessageRole.ASSISTANT && it.id !in roomTurnStartIds &&
                    (it.speakerId == null || it.speakerId == turnSpeaker)
            }
        }
        val pending = if (turnSpeaker == null) {
            raw
        } else {
            raw.mapIndexed { index, message ->
                val isNewThisWake = message.id !in roomTurnStartIds
                val tagged = if (message.role == MessageRole.ASSISTANT && message.speakerId == null && isNewThisWake) {
                    message.copy(speakerId = turnSpeaker)
                } else {
                    message
                }
                val turnTagged = if (turnTag != null && tagged.role == MessageRole.ASSISTANT && isNewThisWake &&
                    tagged.annotations.none { it is me.rerere.ai.ui.UIMessageAnnotation.RoomTurn }
                ) {
                    tagged.copy(annotations = tagged.annotations + turnTag)
                } else {
                    tagged
                }
                // Applied to every emission (the loop re-emits its own copies), so the
                // record survives the loop adding its own recall annotation at the end.
                if (index == replyIndex) {
                    me.rerere.rikkahub.room.RoomPrivateRecall.mark(turnTagged, privateIds)
                } else {
                    turnTagged
                }
            }
        }
        // Rooms: only this member's own messages, by id (peers write at the same time).
        if (roomTurn != null) {
            roomTurn.apply(pending)
            return
        }
        // Every other turn (1:1, Regenerate, Continue, an approval resume, every retry)
        // writes back by id. The input is the list the loop started from: the view, which
        // a compaction during the turn replaces, else the regenerate's slice.
        val inputSize = (history.view.compactedMessageView?.messages ?: history.messagesForGeneration).size
        pending.drop(inputSize).lastOrNull()?.let { progress.turnReplyId = it.id }
        host.updateConversationState(conversationId) { current ->
            ContextCompactionView.mergeGeneratedMessages(
                conversation = current,
                generatedMessages = pending,
                inputSize = inputSize,
                versionOfNodeId = history.regenerateNodeId,
            )
        }
    }
}
