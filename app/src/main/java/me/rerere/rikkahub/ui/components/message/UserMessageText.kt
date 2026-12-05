package me.rerere.rikkahub.ui.components.message

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.ui.components.richtext.HighlightCodeBlock

/** U8f - a piece of what the owner typed: words as typed, or a fenced code block. */
internal sealed interface TypedPiece {
    data class Words(val text: String) : TypedPiece
    data class Code(val language: String, val code: String) : TypedPiece
}

/**
 * What the owner typed, split at ``` fences: the words stay as typed (no Markdown, so "*", "#"
 * and "1." mean what they say), and each fenced block is code. An unclosed fence runs to the end.
 */
internal fun typedPieces(text: String): List<TypedPiece> {
    val pieces = mutableListOf<TypedPiece>()
    val words = StringBuilder()
    var code: StringBuilder? = null
    var language = ""
    fun flushWords() {
        val w = words.toString().trim('\n')
        if (w.isNotBlank()) pieces += TypedPiece.Words(w)
        words.setLength(0)
    }
    for (line in text.split('\n')) {
        val fence = line.trimStart().startsWith("```")
        val open = code
        when {
            open == null && fence -> {
                flushWords()
                code = StringBuilder()
                language = line.trimStart().removePrefix("```").trim()
            }
            open != null && fence && line.trim() == "```" -> {
                pieces += TypedPiece.Code(language, open.toString().trimEnd('\n'))
                code = null
            }
            open != null -> open.append(line).append('\n')
            else -> words.append(line).append('\n')
        }
    }
    code?.let { pieces += TypedPiece.Code(language, it.toString().trimEnd('\n')) }
    flushWords()
    return pieces
}

/** The owner's message: plain words, with fenced code highlighted. */
@Composable
internal fun UserMessageText(content: String, modifier: Modifier = Modifier) {
    val pieces = remember(content) { typedPieces(content) }
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        pieces.forEach { piece ->
            when (piece) {
                is TypedPiece.Words -> Text(text = piece.text, style = LocalTextStyle.current)
                is TypedPiece.Code -> HighlightCodeBlock(
                    code = piece.code,
                    language = piece.language.ifBlank { "text" },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}
