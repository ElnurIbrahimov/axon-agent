package me.rerere.rikkahub.ui.context

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Where a piece of a reply goes once it is selected: [onQuote] puts it above the draft in the
 * composer, [onExplain] sends it straight away with a request to explain it.
 */
class QuoteSink(val onQuote: (String) -> Unit, val onExplain: (String) -> Unit)

/** Provided by the chat page; null elsewhere, where the reply menu keeps only its own items. */
val LocalQuoteSink = staticCompositionLocalOf<QuoteSink?> { null }

/** "> " before every line, trimmed, cut at [maxChars] with an ellipsis. */
fun formatQuote(raw: String, maxChars: Int = 1500): String {
    val trimmed = raw.trim()
    val text = if (trimmed.length > maxChars) trimmed.take(maxChars).trimEnd() + "\u2026" else trimmed
    return text.lines().joinToString("\n") { line -> if (line.isBlank()) ">" else "> $line" }
}

/**
 * The part of [full] (a reply's text, as written) from where [selected] (the same text as shown,
 * without its Markdown marks) begins. Tries the whole selection, then its first line, then its
 * first five and three words; when none is found, the whole reply.
 */
fun readFromHere(full: String, selected: String): String {
    val picked = selected.trim()
    if (picked.isEmpty()) return full
    val firstLine = picked.lineSequence().first().trim()
    // Shown text joins the source's soft line breaks with spaces: shorter probes cross them.
    val words = firstLine.split(' ').filter { it.isNotBlank() }
    val start = listOf(picked, firstLine, words.take(5).joinToString(" "), words.take(3).joinToString(" "))
        .filter { it.length >= 3 }
        .firstNotNullOfOrNull { probe -> full.indexOf(probe).takeIf { it >= 0 } }
        ?: return full
    return full.substring(start)
}

/** The quote above whatever was already typed, a blank line between. */
fun composeQuotedText(quote: String, typed: String): String =
    if (typed.isBlank()) "$quote\n\n" else "$quote\n\n$typed"

/**
 * Runs the selection menu's own Copy and reads back what it put on the clipboard: Compose has
 * no public way to read the selected text. Android shows its small "Copied" bubble, and the
 * text stays on the clipboard. Null when the copy did not land in time: the clipboard then
 * still held what was copied before (a password, say), which Explain used to send to the model.
 */
suspend fun copySelectionText(context: Context, copy: () -> Unit): String? {
    val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return null
    val changed = CompletableDeferred<Unit>()
    val listener = ClipboardManager.OnPrimaryClipChangedListener { changed.complete(Unit) }
    clipboard.addPrimaryClipChangedListener(listener)
    val copied = try {
        copy()
        withTimeoutOrNull(600) { changed.await() } != null
    } finally {
        clipboard.removePrimaryClipChangedListener(listener)
    }
    if (!copied) return null
    val clip = clipboard.primaryClip ?: return null
    if (clip.itemCount == 0) return null
    return clip.getItemAt(0).coerceToText(context)?.toString()
}
