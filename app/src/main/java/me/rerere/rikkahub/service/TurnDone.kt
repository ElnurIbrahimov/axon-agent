package me.rerere.rikkahub.service

import kotlin.uuid.Uuid
import kotlinx.datetime.LocalDateTime
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation

/** A chat's last reply, as it stood at some moment: which message, and when it was last written. */
data class ReplyMark(val messageId: Uuid, val finishedAt: LocalDateTime?)

internal fun Conversation.lastReplyMark(): ReplyMark? =
    currentMessages.lastOrNull { it.role == MessageRole.ASSISTANT }?.let { ReplyMark(it.id, it.finishedAt) }

/**
 * A turn ended ([ChatService.turnDoneFlow]).
 *
 * [replyBefore] is the chat's last reply as it stood when the turn began: a turn that failed
 * before writing anything leaves that same reply last, and the Telegram relay used to send it
 * again as if it were new. [startedInApp]: he started the turn in the app or the web companion
 * (typed it, Regenerate, Continue), as opposed to a report coming back (a helper's result, an
 * automation's turn) or an approval he gave.
 */
data class TurnDone(
    val conversationId: Uuid,
    val replyBefore: ReplyMark?,
    val startedInApp: Boolean,
)

/**
 * What the Telegram relay sends to [toOwnerChat]'s chat for a turn it did not drive itself, or null.
 *
 * Only a reply this turn wrote (or wrote into, as a resumed or continued reply is) and that did not
 * fail. A turn he started in the app on a chat that is not his own (a group, someone else's chat)
 * stays in the app unless he chose otherwise ([relayAppTurnsToOthers]): a private question he
 * asked in the app was posted to the group.
 */
internal fun externalReplyToRelay(
    conversation: Conversation,
    done: TurnDone,
    toOwnerChat: Boolean,
    relayAppTurnsToOthers: Boolean,
): String? {
    if (done.startedInApp && !toOwnerChat && !relayAppTurnsToOthers) return null
    val last = conversation.currentMessages.lastOrNull { it.role == MessageRole.ASSISTANT } ?: return null
    if (done.replyBefore != null && done.replyBefore == ReplyMark(last.id, last.finishedAt)) return null
    if (last.stopReason == "failed") return null
    return last.parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }.trim().ifBlank { null }
}
