package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart

/**
 * E1 - the owner redirects a running task. A note sent while a reply is being written is stamped
 * on that reply at the next step boundary ([withSteers]); on the wire the reply is split there and
 * the note goes in as a user turn ([withSteersExpanded]). Read once, at a fixed place: the request
 * prefix before it stays the same (cache-friendly), the note is not repeated on every later step
 * (repeating it re-ran side effects), and later turns still see it because it is stored.
 */
internal fun UIMessage.withSteers(notes: List<String>, nowMs: Long): UIMessage =
    if (notes.isEmpty()) this else copy(
        annotations = annotations + notes.map { UIMessageAnnotation.Steer(text = it, partIndex = parts.size, atMs = nowMs) },
    )

/** How a stored note reads to the model. */
internal fun steerText(note: String): String =
    "(The owner wrote this while you were working. Take it into account from here on.)\n$note"

internal fun List<UIMessage>.withSteersExpanded(): List<UIMessage> {
    if (none { it.role == MessageRole.ASSISTANT && it.annotations.any { a -> a is UIMessageAnnotation.Steer } }) return this
    return flatMap { message ->
        val steers = message.annotations.filterIsInstance<UIMessageAnnotation.Steer>()
        if (message.role != MessageRole.ASSISTANT || steers.isEmpty()) return@flatMap listOf(message)
        val out = mutableListOf<UIMessage>()
        var from = 0
        steers.sortedBy { it.partIndex }.forEach { steer ->
            val at = steer.partIndex.coerceIn(from, message.parts.size)
            if (at > from) out += message.copy(parts = message.parts.subList(from, at))
            out += UIMessage(
                role = MessageRole.USER,
                parts = listOf(UIMessagePart.Text(steerText(steer.text))),
                isSynthetic = true,
            )
            from = at
        }
        // A note at the very end is the newest turn: the model reads it and carries on.
        if (from < message.parts.size) out += message.copy(parts = message.parts.subList(from, message.parts.size))
        out
    }
}
