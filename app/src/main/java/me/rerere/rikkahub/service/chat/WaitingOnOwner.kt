package me.rerere.rikkahub.service.chat

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.ai.ui.UIMessagePart
import kotlin.uuid.Uuid

/**
 * U1 - one chat whose newest reply waits on the owner: a step to approve, or a question to
 * answer. The "waiting on you" lane shows these in the chat header, the drawer and on Today.
 */
data class WaitingOnOwner(
    val conversationId: Uuid,
    val title: String,
    /** The first call that waits. */
    val tool: UIMessagePart.Tool,
    /** How many calls wait in this chat. */
    val count: Int,
    /** An ask_user call rather than an approval. */
    val isQuestion: Boolean,
    /** The question's first line, when it has one. */
    val question: String?,
    val updatedAtMs: Long,
)

/** The ids of the calls that wait in a message's parts (the lane's cheap change signal). */
internal fun pendingCallIds(parts: List<UIMessagePart>?): List<String> =
    parts.orEmpty().filterIsInstance<UIMessagePart.Tool>().filter { it.isPending }.map { it.toolCallId }

/** The waiting item for a chat's newest message, or null when nothing in it waits. */
internal fun waitingIn(conversationId: Uuid, title: String, updatedAtMs: Long, parts: List<UIMessagePart>?): WaitingOnOwner? {
    val pending = parts.orEmpty().filterIsInstance<UIMessagePart.Tool>().filter { it.isPending }
    val first = pending.firstOrNull() ?: return null
    val asks = first.toolName == ASK_USER
    return WaitingOnOwner(
        conversationId = conversationId,
        title = title,
        tool = first,
        count = pending.size,
        isQuestion = asks,
        question = if (asks) firstQuestion(first) else null,
        updatedAtMs = updatedAtMs,
    )
}

/** An ask_user call's first question. */
private fun firstQuestion(tool: UIMessagePart.Tool): String? {
    val questions = (tool.inputAsJson() as? JsonObject)?.get("questions") as? JsonArray ?: return null
    val first = questions.firstOrNull() as? JsonObject ?: return null
    return (first["question"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
}

private const val ASK_USER = "ask_user"
