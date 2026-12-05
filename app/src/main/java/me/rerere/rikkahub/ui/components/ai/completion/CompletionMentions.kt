package me.rerere.rikkahub.ui.components.ai.completion

import androidx.compose.ui.text.TextRange

/** One trigger mention (`@query` / `/query`) found before the cursor. */
internal data class Mention(val query: String, val range: TextRange)

/**
 * SOTA plan 4.2 - finds a trigger mention (`@` or `/`) ending at the cursor: the trigger
 * must start a word (start of text or after whitespace/bracket) and the query must not
 * contain whitespace. Shared by the conversation/snippet completion providers so their
 * replacement ranges match and their lists merge in one popup.
 */
internal fun findMention(text: String, cursor: Int, trigger: Char): Mention? {
    if (cursor < 0 || cursor > text.length) return null
    val prefix = text.substring(0, cursor)
    val start = prefix.lastIndexOf(trigger)
    if (start < 0) return null
    if (start > 0 && !text[start - 1].isMentionBoundary()) return null
    val query = prefix.substring(start + 1)
    if (query.any { it.isWhitespace() }) return null
    return Mention(query = query, range = TextRange(start, cursor))
}

internal fun Char.isMentionBoundary(): Boolean =
    isWhitespace() || this in "([{<\"'"
