package me.rerere.rikkahub.ui.components.message.tools

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.tools.ShellApprovalText
import me.rerere.rikkahub.utils.JsonInstantPretty
import me.rerere.rikkahub.utils.SecretRedaction
import me.rerere.rikkahub.workflow.tools.WorkflowApprovalRenderer

/** The longest argument the card's own lines still show whole. */
internal const val CARD_LINE_CHARS = 40

/** What the card's own lines say, which [wholeArguments] is measured against. */
internal sealed interface CardLine {
    /** The first few arguments as "key: value" ([ApprovalSentence.keyArgs]). */
    data object Arguments : CardLine

    /** A sentence that shows the arguments named in [says] as they are ([ApprovalSentence.says]). */
    data class Sentence(val says: Set<String>) : CardLine

    /** A renderer's own title and detail, as they stand on the card. */
    data class Words(val text: String) : CardLine
}

/**
 * Every argument of a call that its card's own lines ([line]) do not show in full, whole, whatever
 * its length: he approves what he can read. Secrets are masked and hidden characters written out.
 *
 * Only two things are left out unsaid. An argument that is null is not there. And a plain `false`
 * next to a sentence is what the call does anyway; the "key: value" line makes no such claim, so
 * there a `false` it has no room for is listed too.
 */
internal fun wholeArguments(args: JsonObject, line: CardLine): List<Pair<String, String>> {
    val safe = SecretRedaction.redact(args) as JsonObject
    val said = when (line) {
        CardLine.Arguments -> lineArguments(safe).keys
        is CardLine.Sentence -> line.says
        is CardLine.Words -> keysIn(line.text, safe)
    }
    return safe.mapNotNull { (key, value) ->
        if (value is JsonNull) return@mapNotNull null
        val plain = value as? JsonPrimitive
        if (line != CardLine.Arguments && plain != null && !plain.isString && plain.booleanOrNull == false) return@mapNotNull null
        val text = plain?.content ?: JsonInstantPretty.encodeToString(value)
        val (shown, hidden) = ShellApprovalText.reveal(text)
        // A long value is cut in the line or by the screen's edge, so it is never "said".
        if (key in said && hidden == 0 && fitsOneLine(text)) return@mapNotNull null
        ShellApprovalText.reveal(key.replace('_', ' ')).first to shown + dateOf(key, plain)
    }
}

private fun fitsOneLine(text: String): Boolean = text.length <= CARD_LINE_CHARS && '\n' !in text

/**
 * The arguments whose text stands in [words]. Longest first, and each takes its place away: a
 * file's content "notes" is not said by the path "notes.txt" next to it. A bare number may stand
 * there by chance, so it never counts.
 */
private fun keysIn(words: String, args: JsonObject): Set<String> {
    var rest = words
    return args.entries
        .mapNotNull { (key, value) -> (value as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.let { key to it } }
        .filter { (_, text) -> text.isNotEmpty() && text.toDoubleOrNull() == null }
        .sortedByDescending { (_, text) -> text.length }
        .mapNotNullTo(HashSet()) { (key, text) ->
            val at = wordsAt(rest, text)
            if (at < 0) return@mapNotNullTo null
            rest = rest.replaceRange(at, at + text.length, "|")
            key
        }
}

/** " (23 Dec 2026 09:00)" behind a time given in milliseconds, which nobody can read. */
private fun dateOf(key: String, value: JsonPrimitive?): String {
    val ms = value?.content?.toLongOrNull()?.takeIf { key.endsWith("_unix_ms") && it in 1..MAX_DATED_MS } ?: return ""
    return " (" + Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault())
        .format(DateTimeFormatter.ofPattern("d MMM yyyy HH:mm", Locale.getDefault())) + ")"
}

/** The year 9999: a number past it is no date. */
private const val MAX_DATED_MS = 253_402_300_799_999L

/**
 * [wholeArguments] on the card: a short one as a line of its own (numbers and flags share one), a
 * long one in a scrolling box under its name.
 */
@Composable
internal fun WholeArguments(tool: UIMessagePart.Tool, line: CardLine) {
    // A shell call's own body already shows all of it.
    if (ShellApprovalText.hasBody(tool.toolName)) return
    val listed = remember(tool, line) {
        val args = tool.inputAsJson().let { if (WorkflowApprovalRenderer.isWorkflowTool(tool.toolName)) WorkflowApprovalRenderer.redact(it) else it }
        (args as? JsonObject)?.let { wholeArguments(it, line) }.orEmpty()
    }
    val (short, long) = listed.partition { (_, text) -> fitsOneLine(text) }
    val (numbers, words) = short.partition { (_, text) -> text == "true" || text.toDoubleOrNull() != null }
    if (numbers.isNotEmpty()) ArgumentLine(numbers.joinToString(" · ") { (name, text) -> "$name: $text" })
    words.forEach { (name, text) -> ArgumentLine("$name: " + text.ifBlank { stringResource(R.string.termux_approval_empty) }) }
    long.forEach { (name, text) ->
        ArgumentLine(name)
        CodeBox(text)
    }
}

@Composable
private fun ArgumentLine(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
