package me.rerere.rikkahub.service

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.finishReasoning
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.updateRoomMessage
import kotlin.uuid.Uuid

/*
 * The moment a reply ends. The chat keeps a message's node, and the screen skips redrawing it,
 * only while the message is the same object; the end of a reply used to hand every message of
 * the chat a fresh copy, so the whole visible chat recomposed at once ("the finish pops").
 */

/** Open reasoning closed on every message; a node with none open is kept as it is. */
internal fun List<MessageNode>.withReasoningFinished(): List<MessageNode> = map { node ->
    val closed = node.messages.map { it.finishReasoning() }
    if (closed.indices.all { closed[it] === node.messages[it] }) node else node.copy(messages = closed)
}

/**
 * [incoming] with each message that equals the one the chat already holds at the same place
 * swapped back for the held instance. Output transformers copy messages they did not change (the
 * image-to-file pass copies every message at the end of each step), and a copy, however equal,
 * cost its node. Returns [incoming] itself when nothing was swapped.
 */
internal fun reuseUnchangedMessages(current: List<UIMessage>, incoming: List<UIMessage>): List<UIMessage> {
    var out: MutableList<UIMessage>? = null
    for (index in incoming.indices) {
        val held = current.getOrNull(index) ?: break
        val next = incoming[index]
        if (held !== next && held.id == next.id && held == next) {
            val target = out ?: incoming.toMutableList()
            target[index] = held
            out = target
        }
    }
    return out ?: incoming
}

/**
 * Rooms: a member stopped mid-reply, marked stopped on its OWN last message ([ownIds]), never a
 * peer's, so the reply reads as cut short and offers Continue instead of passing for a finished
 * answer. A message that already says why it stopped is left alone (see withStopMark for 1:1).
 */
internal fun withRoomStopMark(
    conversation: Conversation,
    ownIds: Set<Uuid>,
    now: LocalDateTime = kotlin.time.Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()),
): Conversation {
    if (ownIds.isEmpty()) return conversation
    val own = conversation.currentMessages.lastOrNull { it.id in ownIds } ?: return conversation
    if (own.role != MessageRole.ASSISTANT || own.stopReason != null) return conversation
    return conversation.updateRoomMessage(own.id) { message ->
        message.copy(
            stopReason = me.rerere.rikkahub.data.ai.STOP_REASON_CANCELLED,
            finishedAt = message.finishedAt ?: now,
        )
    }
}
