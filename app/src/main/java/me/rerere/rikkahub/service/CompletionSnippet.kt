package me.rerere.rikkahub.service

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation

/**
 * Delivery preview for the completion notification: the last assistant text in
 * [conversation], whitespace-collapsed and capped at [max] characters. Null when the
 * conversation is missing or holds no assistant text - an empty preview would render as
 * a blank notification line, and failed runs are covered by the failure chip.
 */
internal fun completionSnippet(conversation: Conversation?, max: Int = 160): String? {
    val text = conversation?.currentMessages
        ?.lastOrNull { it.role == MessageRole.ASSISTANT }
        ?.parts
        ?.filterIsInstance<UIMessagePart.Text>()
        ?.joinToString(" ") { it.text }
        ?.let { me.rerere.rikkahub.ui.components.message.cleanSpokenText(it) }
        ?.replace(Regex("\\s+"), " ")
        ?.trim()
        .orEmpty()
    if (text.isEmpty()) return null
    return if (text.length <= max) text else text.take(max).trimEnd() + "\u2026"
}
