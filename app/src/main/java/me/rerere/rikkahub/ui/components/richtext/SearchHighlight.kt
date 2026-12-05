package me.rerere.rikkahub.ui.components.richtext

import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString

/** The words being searched in this chat; their matches in the messages are drawn highlighted. */
data class ChatSearchHighlight(val query: String, val background: Color, val color: Color)

/** Set around the chat list while "Search this chat" has words in it; null otherwise. */
val LocalChatSearch = compositionLocalOf<ChatSearchHighlight?> { null }

/** The piece being read aloud from this message; null when this message is not being read. */
val LocalSpokenText = compositionLocalOf<String?> { null }

/**
 * Where [spoken] sits in [text]. The reader trims and joins its phrases (dropping the spaces
 * between them), so the match ignores whitespace. A piece longer than this paragraph (one that
 * runs over several list items) lights the whole paragraph; null when it is not here.
 */
internal fun spokenRange(text: String, spoken: String): IntRange? {
    if (text.isBlank() || spoken.isBlank()) return null
    val positions = ArrayList<Int>(text.length)
    val compact = StringBuilder(text.length)
    // Replies show typeset marks (’ “ … –); the reader speaks the raw text: fold them back.
    text.forEachIndexed { i, c ->
        when {
            c.isWhitespace() -> Unit
            c == '…' -> repeat(3) { compact.append('.'); positions += i }
            c == '–' -> repeat(2) { compact.append('-'); positions += i }
            else -> {
                compact.append(foldQuote(c))
                positions += i
            }
        }
    }
    val needle = spoken.filterNot { it.isWhitespace() }.map(::foldQuote).joinToString("")
    if (compact.isEmpty() || needle.isEmpty()) return null
    val at = compact.indexOf(needle)
    if (at >= 0) return positions[at]..positions[at + needle.length - 1]
    if (needle.contains(compact)) return 0 until text.length
    return null
}

/** [text] with the piece being read aloud marked; unchanged when it is not in this paragraph. */
internal fun highlightSpoken(text: AnnotatedString, spoken: String, background: Color): AnnotatedString {
    val range = spokenRange(text.text, spoken) ?: return text
    return buildAnnotatedString {
        append(text)
        addStyle(SpanStyle(background = background), range.first, range.last + 1)
    }
}

/** [text] with every case-insensitive occurrence of [query] marked; unchanged when there is none. */
internal fun highlightMatches(text: AnnotatedString, query: String, background: Color, color: Color): AnnotatedString {
    val typed = query.trim()
    if (typed.isEmpty()) return text
    // Typeset quotes match typed ones (one character for one, so positions hold).
    val plain = String(CharArray(text.text.length) { foldQuote(text.text[it]) })
    val needle = String(CharArray(typed.length) { foldQuote(typed[it]) })
    var index = plain.indexOf(needle, ignoreCase = true)
    if (index < 0) return text
    return buildAnnotatedString {
        append(text)
        val style = SpanStyle(background = background, color = color)
        while (index >= 0) {
            addStyle(style, index, index + needle.length)
            index = plain.indexOf(needle, index + needle.length, ignoreCase = true)
        }
    }
}
