package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation

/** One contiguous run in a word-level diff. */
enum class DiffKind { SAME, REMOVED, ADDED }

data class DiffChunk(val kind: DiffKind, val text: String)

/**
 * The diff as one flowing text, the way it was written: removed and added runs keep their place
 * in the sentence with their own style. The spaces between runs stay unstyled, so two marked
 * runs side by side read as two.
 */
internal fun diffAnnotatedString(chunks: List<DiffChunk>, removed: SpanStyle, added: SpanStyle): AnnotatedString =
    buildAnnotatedString {
        chunks.forEachIndexed { index, chunk ->
            if (index > 0) append(' ')
            when (chunk.kind) {
                DiffKind.SAME -> append(chunk.text)
                DiffKind.REMOVED -> withStyle(removed) { append(chunk.text) }
                DiffKind.ADDED -> withStyle(added) { append(chunk.text) }
            }
        }
    }

private const val MAX_DIFF_TOKENS = 1500

/**
 * SOTA plan 4.3 - word-level diff between the previous and the new assistant answer.
 * LCS over whitespace tokens; inputs beyond [MAX_DIFF_TOKENS] tokens fall back to a
 * coarse whole-text comparison so a pathological answer can never hang the UI.
 */
internal fun wordDiff(old: String, new: String): List<DiffChunk> {
    if (old == new) return if (old.isEmpty()) emptyList() else listOf(DiffChunk(DiffKind.SAME, old))
    if (old.isBlank()) return listOf(DiffChunk(DiffKind.ADDED, new))
    if (new.isBlank()) return listOf(DiffChunk(DiffKind.REMOVED, old))

    val oldTokens = old.split(' ')
    val newTokens = new.split(' ')
    if (oldTokens.size > MAX_DIFF_TOKENS || newTokens.size > MAX_DIFF_TOKENS) {
        return listOf(DiffChunk(DiffKind.REMOVED, old), DiffChunk(DiffKind.ADDED, new))
    }

    val n = oldTokens.size
    val m = newTokens.size
    val dp = Array(n + 1) { IntArray(m + 1) }
    for (i in n - 1 downTo 0) {
        for (j in m - 1 downTo 0) {
            dp[i][j] = if (oldTokens[i] == newTokens[j]) {
                dp[i + 1][j + 1] + 1
            } else {
                maxOf(dp[i + 1][j], dp[i][j + 1])
            }
        }
    }

    val chunks = mutableListOf<DiffChunk>()
    fun push(kind: DiffKind, token: String) {
        val last = chunks.lastOrNull()
        if (last != null && last.kind == kind) {
            chunks[chunks.size - 1] = last.copy(text = last.text + " " + token)
        } else {
            chunks += DiffChunk(kind, token)
        }
    }

    var i = 0
    var j = 0
    while (i < n && j < m) {
        when {
            oldTokens[i] == newTokens[j] -> {
                push(DiffKind.SAME, oldTokens[i]); i++; j++
            }
            dp[i + 1][j] >= dp[i][j + 1] -> {
                push(DiffKind.REMOVED, oldTokens[i]); i++
            }
            else -> {
                push(DiffKind.ADDED, newTokens[j]); j++
            }
        }
    }
    while (i < n) { push(DiffKind.REMOVED, oldTokens[i]); i++ }
    while (j < m) { push(DiffKind.ADDED, newTokens[j]); j++ }
    return chunks
}

/** Session-scoped view state: the replaced answer vs its replacement (newText set when done). */
data class RegenDiff(val previousText: String, val newText: String?)

/** The text of the last assistant message in [conversation], or null. */
internal fun lastAssistantText(conversation: Conversation?): String? {
    val message = conversation?.messageNodes?.asReversed()
        ?.map { it.currentMessage }
        ?.firstOrNull { it.role == MessageRole.ASSISTANT }
        ?: return null
    val text = message.parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
    return text.takeIf { it.isNotBlank() }
}
