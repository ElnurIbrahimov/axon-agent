package me.rerere.rikkahub.ui.context

import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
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
 * Reads a text selection without touching the system clipboard. Compose has no public way to read
 * the selected text, so Quote, Explain and Read from here run the selection menu's own Copy; that
 * Copy writes to the clipboard the selection finds in composition, and this one, provided around
 * the reply, takes it while [capture] waits for it. They used to put the selection on the system
 * clipboard over whatever he had copied (a password, say). Every other write (his own Copy, a code
 * block's copy button) goes through to [system].
 */
class SelectionCapture(private val system: Clipboard) : Clipboard {
    private var waiting: CompletableDeferred<String?>? = null

    override suspend fun getClipEntry(): ClipEntry? = system.getClipEntry()

    override suspend fun setClipEntry(clipEntry: ClipEntry?) {
        val taker = waiting
        if (taker == null) {
            system.setClipEntry(clipEntry)
            return
        }
        waiting = null
        val clip = clipEntry?.clipData
        taker.complete(if (clip == null || clip.itemCount == 0) null else clip.getItemAt(0).text?.toString())
    }

    @Deprecated("Use platform-specific extension to get platform reference")
    @Suppress("DEPRECATION")
    override val nativeClipboard: android.content.ClipboardManager
        get() = system.nativeClipboard

    /**
     * Runs [copy] (the selection menu's Copy) and returns what it copied. Null when nothing came
     * within [timeoutMs]: the caller says so instead of quietly doing nothing.
     */
    suspend fun capture(timeoutMs: Long = 600, copy: () -> Unit): String? {
        val taker = CompletableDeferred<String?>()
        waiting = taker
        return try {
            copy()
            withTimeoutOrNull(timeoutMs) { taker.await() }
        } finally {
            if (waiting === taker) waiting = null
        }
    }
}
