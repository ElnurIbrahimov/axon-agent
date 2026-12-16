package me.rerere.rikkahub.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.isEmptyInputMessage
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.localFileUrls
import kotlin.uuid.Uuid

data class QueuedMessage(
    val id: Uuid = Uuid.random(),
    val parts: List<UIMessagePart>,
    val answer: Boolean = true,
    val isEditing: Boolean = false,
    /** Research upgrade R3.1 - the depth picked for this message ("research" | "deep"), carried onto it. */
    val researchDepth: String? = null,
    /** Set when the app itself wrote this message to drive a run (see UIMessage.appOrigin). */
    val appOrigin: String? = null,
    /** Rooms: the member whose message the owner replied to. */
    val replyTo: Uuid? = null,
    /** Rooms: the message of [replyTo] he swiped to reply to; null = her latest. */
    val replyToMessage: Uuid? = null,
    /** Rooms: only [replyTo] sees it. */
    val whisper: Boolean = false,
    /** Rooms: "Hear X out" for [replyTo], the round's lone dissenter. */
    val hearOut: Boolean = false,
    // Optional in-memory observer; null result means the queued message was withdrawn.
    val reply: CompletableDeferred<String?>? = null,
    /** A sender that waits for this message's own turn (Telegram, the room standup). */
    val ticket: TurnTicket? = null,
    /**
     * Kept from before the process died: held, passed over by [MessageQueue.takeNext], until his
     * Resume ([MessageQueue.releaseRestored]).
     */
    val restored: Boolean = false,
    /**
     * Sent from the web companion: its turn is the browser's (asks as if YOLO were off,
     * WebCompanionTurns) when it is sent, however long it waited and whatever he typed meanwhile.
     */
    val webTurn: Boolean = false,
    /** He typed it himself (the app, his own Telegram chat): its turn gives YOLO back when it is sent. */
    val ownerTyped: Boolean = false,
    /**
     * Someone else wrote it (a group's or a second person's Telegram chat): he is not present for
     * its turn, so its job holds the not-present mark (no My servers, web_fetch writes or keys),
     * however long it waited. Never kept across a restart.
     */
    val notPresent: Boolean = false,
    /** Someone else's message: their Telegram name, kept on it (UIMessageAnnotation.Sender). */
    val senderName: String? = null,
)

/**
 * One queued message's turn, for a sender that must follow its own reply and not just "whatever
 * runs in the chat now": [started] when the message's job begins, [userMessageId] once it is in
 * the conversation (and [saved] with it), [finished] when that job ends (or the message is dropped
 * from the queue).
 */
class TurnTicket {
    val started = CompletableDeferred<Unit>()
    val finished = CompletableDeferred<Unit>()

    /**
     * Completes with the message's id once it is in the conversation. [drop] leaves it open: a
     * message put back in the queue (its job ended before the save) completes it when it lands, and
     * one that never lands leaves it open, to be collected with the ticket.
     */
    val saved = CompletableDeferred<Uuid>()

    @Volatile
    var userMessageId: Uuid? = null

    /** Ends the ticket without a turn (the message never ran). */
    fun drop() {
        started.complete(Unit)
        finished.complete(Unit)
    }
}

data class MessageQueueState(
    val messages: List<QueuedMessage> = emptyList(),
    val paused: Boolean = false,
) {
    /** Something here waits for his Resume: a paused queue, or messages kept from before the app closed. */
    val waitsForResume: Boolean get() = paused || messages.any { it.restored }
}

internal fun unreferencedQueuedAttachmentUrls(
    previous: QueuedMessage,
    conversations: List<Conversation>,
    pendingMessages: List<QueuedMessage>,
): Set<String> {
    val retainedParts = conversations.flatMap { conversation ->
        conversation.messageNodes.flatMap { node -> node.messages.flatMap { it.parts } }
    } + pendingMessages.flatMap { it.parts }
    return previous.parts.localFileUrls() - retainedParts.localFileUrls()
}

/** Pending input is kept outside conversation history until dispatched. */
class MessageQueuePausedException : IllegalStateException()

class MessageQueue {
    private val mutableState = MutableStateFlow(MessageQueueState())
    val state = mutableState.asStateFlow()

    @Synchronized
    fun enqueue(
        parts: List<UIMessagePart>,
        answer: Boolean = true,
        reply: CompletableDeferred<String?>? = null,
        researchDepth: String? = null,
        appOrigin: String? = null,
        replyTo: Uuid? = null,
        whisper: Boolean = false,
        ticket: TurnTicket? = null,
        hearOut: Boolean = false,
        replyToMessage: Uuid? = null,
        restored: Boolean = false,
        notPresent: Boolean = false,
        senderName: String? = null,
        webTurn: Boolean = false,
        ownerTyped: Boolean = false,
    ) {
        if (parts.isEmptyInputMessage()) {
            reply?.complete(null)
            ticket?.drop()
            return
        }
        mutableState.value = state.value.copy(
            messages = state.value.messages + QueuedMessage(
                parts = parts.toList(),
                answer = answer,
                reply = reply,
                ticket = ticket,
                researchDepth = researchDepth,
                appOrigin = appOrigin,
                replyTo = replyTo,
                replyToMessage = replyToMessage?.takeIf { replyTo != null && !whisper },
                whisper = whisper && replyTo != null,
                hearOut = hearOut && replyTo != null && !whisper,
                restored = restored,
                notPresent = notPresent,
                senderName = senderName,
                webTurn = webTurn,
                ownerTyped = ownerTyped,
            ),
        )
    }

    /**
     * The next message to send. Messages kept from before the app closed ([QueuedMessage.restored])
     * are passed over until [releaseRestored]: whatever is sent meanwhile goes ahead and is answered.
     */
    @Synchronized
    fun takeNext(): QueuedMessage? {
        val current = state.value
        if (current.paused) return null
        val next = current.messages.firstOrNull { !it.restored }?.takeUnless { it.isEditing } ?: return null
        mutableState.value = current.copy(messages = current.messages.filterNot { it.id == next.id })
        return next
    }

    /**
     * Phase 8.2 - put a dispatched-but-not-yet-persisted message back at the head of the
     * queue. Used when a send job is cancelled in the window between takeNext() and the
     * saveConversation() that persists the user message; without this the message is
     * silently lost. Position-preserving: the requeued message runs before anything
     * enqueued after it, matching the original submission order. Duplicate requeues of
     * an already-queued message are a no-op.
     */
    @Synchronized
    fun requeueFront(message: QueuedMessage) {
        if (state.value.messages.any { it.id == message.id }) return
        mutableState.value = state.value.copy(messages = listOf(message) + state.value.messages)
    }

    @Synchronized
    fun remove(id: Uuid): QueuedMessage? {
        val removed = state.value.messages.find { it.id == id } ?: return null
        mutableState.value =
            state.value.copy(messages = state.value.messages.filterNot { it.id == id })
        removed.reply?.complete(null)
        removed.ticket?.drop()
        return removed
    }

    @Synchronized
    fun beginEdit(id: Uuid): QueuedMessage? {
        val message = state.value.messages.find { it.id == id && !it.isEditing } ?: return null
        mutableState.value = state.value.copy(
            messages = state.value.messages.map { if (it.id == id) it.copy(isEditing = true) else it },
        )
        return message
    }

    @Synchronized
    fun finishEdit(id: Uuid, parts: List<UIMessagePart>? = null): QueuedMessage? {
        if (parts != null && parts.isEmptyInputMessage()) return null
        val previous = state.value.messages.find { it.id == id } ?: return null
        mutableState.value = state.value.copy(
            messages = state.value.messages.map {
                if (it.id == id) it.copy(
                    parts = parts?.toList() ?: it.parts,
                    isEditing = false
                ) else it
            },
        )
        // 取消编辑只释放占位，不能清理原附件。
        return previous.takeIf { parts != null }
    }

    @Synchronized
    fun pause() {
        mutableState.value = state.value.copy(paused = true)
        state.value.messages.forEach { it.reply?.completeExceptionally(MessageQueuePausedException()) }
    }

    @Synchronized
    fun failReplyWaiters(message: String) {
        state.value.messages.forEach {
            it.reply?.completeExceptionally(IllegalStateException(message))
        }
    }

    /** His Resume only: the messages kept from before the app closed may go now, in their order. */
    @Synchronized
    fun releaseRestored() {
        mutableState.value = state.value.copy(
            messages = state.value.messages.map { if (it.restored) it.copy(restored = false) else it },
        )
    }

    /** Un-pauses the queue; messages kept from before the app closed stay held ([releaseRestored]). */
    @Synchronized
    fun resume() {
        mutableState.value = state.value.copy(paused = false)
    }
}
