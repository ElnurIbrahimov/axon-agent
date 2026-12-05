package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import kotlin.uuid.Uuid

/**
 * The owner's own words from this turn, for style mirroring (StyleTracker), or null when the
 * newest user message is not his:
 *  - the app wrote it: a sub-agent's brief, a scheduled job's task, an automation's prompt, a
 *    Termux nudge, a room peer's line ([UIMessage.appOrigin]), or a request only the wire sees;
 *  - nobody is typing into the chat: a sub-agent, a job, an automation ([unattended]); there is
 *    no chat at all (no [conversationId]).
 * The owner's own channels (Telegram) are attended: that is him typing.
 */
internal fun ownerStyleSample(
    messages: List<UIMessage>,
    conversationId: Uuid?,
    unattended: (Uuid) -> Boolean,
): String? {
    if (conversationId == null || unattended(conversationId)) return null
    val last = messages.lastOrNull { it.role == MessageRole.USER } ?: return null
    if (last.appOrigin != null || last.isSynthetic) return null
    return last.parts.filterIsInstance<UIMessagePart.Text>()
        .joinToString(" ") { it.text }
        .takeIf { it.isNotBlank() }
}
