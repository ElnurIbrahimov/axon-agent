package me.rerere.rikkahub.ui.components.richtext

/**
 * Typewriter marks as typeset ones, by their neighbours: ' becomes ’ (apostrophe or closing) or ‘
 * (opening), " becomes “ or ”. One character for one, so the streaming fade stays aligned.
 * Only when [lengthMayChange] (finished text): ... becomes … and a spaced -- becomes –.
 * [before] and [after] are the characters around [text] in the source, so a quote split into its
 * own token still knows what it sits between. Code never comes through here.
 */
internal fun smartTypography(text: String, before: Char?, after: Char?, lengthMayChange: Boolean): String {
    if (text.isEmpty()) return text
    if (text.none { it == '\'' || it == '"' || (lengthMayChange && (it == '.' || it == '-')) }) return text
    val out = StringBuilder(text.length)
    var i = 0
    while (i < text.length) {
        val c = text[i]
        val prev = if (out.isNotEmpty()) out[out.length - 1] else before
        val next = text.getOrNull(i + 1) ?: after
        when {
            c == '\'' -> out.append(if (closesAfter(prev) || next == null || !next.isLetterOrDigit()) '’' else '‘')
            c == '"' -> out.append(if (opensAfter(prev)) '“' else '”')
            lengthMayChange && c == '.' && prev != '.' && text.startsWith("...", i) && !text.startsWith("....", i) -> {
                out.append('…')
                i += 2
            }
            lengthMayChange && c == '-' && text.startsWith("--", i) && !text.startsWith("---", i) &&
                prev?.isWhitespace() == true && text.getOrNull(i + 2)?.isWhitespace() == true -> {
                out.append('–')
                i += 1
            }
            else -> out.append(c)
        }
        i++
    }
    return out.toString()
}

/** An apostrophe after a letter, a digit or closing punctuation closes (it's, cars', "word".'). */
private fun closesAfter(prev: Char?): Boolean =
    prev != null && (prev.isLetterOrDigit() || prev in ".,!?;:)]}’”*_")

/** A double quote at the start, after a space, an opening bracket or a dash opens. */
private fun opensAfter(prev: Char?): Boolean =
    prev == null || prev.isWhitespace() || prev in "([{‘“-–—/"

/** Folds typeset quotes back to typewriter ones, one character for one (search and read-along match either). */
internal fun foldQuote(c: Char): Char = when (c) {
    '’', '‘' -> '\''
    '“', '”' -> '"'
    else -> c
}
