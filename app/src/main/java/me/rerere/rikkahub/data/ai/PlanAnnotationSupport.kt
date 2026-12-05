package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation

/** Plan step statuses as the card shows them. */
internal object PlanStatus {
    const val PENDING = "pending"
    const val RUNNING = "running"
    const val DONE = "done"
    const val FAILED = "failed"
}

/**
 * This turn's plan: the steps and statuses of the model's latest successful `update_plan`
 * call since the user's message, else the planning pass' [seed] as an all-pending draft. The
 * card used to tick one step per model request whatever the model did; now it shows only
 * what the model reported.
 */
internal fun turnPlan(
    messages: List<UIMessage>,
    seed: List<String>?,
    owner: me.rerere.ai.ui.ReplyOwner? = null,
): UIMessageAnnotation.Plan? {
    val turnStart = messages.indexOfLast { it.role == MessageRole.USER } + 1
    for (index in messages.lastIndex downTo turnStart) {
        // Rooms: a peer's plan is not this member's.
        if (!owner.authored(messages[index])) continue
        val calls = messages[index].parts.filterIsInstance<me.rerere.ai.ui.UIMessagePart.Tool>()
        for (call in calls.asReversed()) {
            if (call.toolName != me.rerere.rikkahub.data.ai.tools.UPDATE_PLAN_TOOL_NAME) continue
            if (!call.isExecuted || toolOutputIsError(call.output)) continue
            val args = runCatching { kotlinx.serialization.json.Json.parseToJsonElement(call.input) }
                .onFailure { android.util.Log.w("PlanAnnotation", "update_plan input is not JSON", it) }
                .getOrNull()
            me.rerere.rikkahub.data.ai.tools.parseUpdatePlan(args)?.let { return it }
        }
    }
    val steps = seed?.takeIf { it.isNotEmpty() } ?: return null
    return UIMessageAnnotation.Plan(steps = steps, statuses = List(steps.size) { PlanStatus.PENDING })
}

/**
 * Rooms: true for a message this member wrote, and for every non-assistant message. Null (a 1:1
 * chat) authors everything. Unlike [me.rerere.ai.ui.ReplyOwner.owns] it ignores the sealed set:
 * the member's earlier reply in the same turn is still its own.
 */
internal fun me.rerere.ai.ui.ReplyOwner?.authored(message: UIMessage): Boolean =
    this == null || message.role != MessageRole.ASSISTANT ||
        message.speakerId == speakerId || (message.speakerId == null && untaggedIsMine)

/**
 * Replaces/attaches [plan] on the LAST assistant message of [messages] when it belongs to the
 * current turn. The replace (not append) keeps re-emits idempotent while the turn streams; no
 * assistant message, a null plan, or a last reply from an earlier turn (a step-0 rewind removed
 * this turn's) leaves the list untouched.
 */
internal fun withPlanAnnotation(
    messages: List<UIMessage>,
    plan: UIMessageAnnotation.Plan?,
): List<UIMessage> {
    if (plan == null) return messages
    val lastIndex = messages.indexOfLast { it.role == MessageRole.ASSISTANT }
    if (lastIndex < 0) return messages
    if (lastIndex < messages.indexOfLast { it.role == MessageRole.USER }) return messages
    val last = messages[lastIndex]
    val withoutPlan = last.annotations.filterNot { it is UIMessageAnnotation.Plan }
    val updated = last.copy(annotations = withoutPlan + plan)
    return messages.toMutableList().also { it[lastIndex] = updated }
}
