package me.rerere.rikkahub.ui.components.message

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import kotlin.uuid.Uuid

/**
 * A reply as it should read outside the app (copy, share, export, Telegram): every citation
 * chip `[citation,host](id)` becomes a numbered reference ` [n]` and the numbered sources are
 * listed at the end, like [me.rerere.rikkahub.data.ai.research.portableReport]. A marker no
 * tool produced is dropped rather than leaking its raw id.
 */
internal fun cleanShareText(text: String, parts: List<UIMessagePart>): String {
    if ("[citation," !in text) return text
    val sources = citationSourcesOf(parts)
    val numbers = LinkedHashMap<String, Int>()
    val body = MARKER_WITH_SPACE.replace(text) { match ->
        val id = match.groupValues[2]
        if (sources[id] == null) "" else " [${numbers.getOrPut(id) { numbers.size + 1 }}]"
    }
    if (numbers.isEmpty()) return body
    return buildString {
        append(body.trimEnd())
        append("\n\nSources:\n")
        numbers.forEach { (id, n) ->
            val source = sources.getValue(id)
            append("$n. ${source.title.ifBlank { source.domain }} - ${source.url}\n")
        }
    }.trimEnd()
}

/** The same reply for the ear or a one-line preview (read-aloud, notifications): no markers at all. */
internal fun cleanSpokenText(text: String): String =
    if ("[citation," !in text) text else MARKER_WITH_SPACE.replace(text, "")

/** Text parts of a message, cleaned for sharing, joined the way copy joins them. */
internal fun cleanShareText(parts: List<UIMessagePart>): String =
    cleanShareText(parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n\n") { it.text }, parts)

/**
 * The question a reply answers, for its share card: the nearest message he wrote before it in
 * [messages] (the chat in order), as one line. Null when there is none.
 */
internal fun shareCardQuestion(messages: List<UIMessage>, replyId: Uuid): String? {
    val at = messages.indexOfFirst { it.id == replyId }
    if (at <= 0) return null
    val asked = messages.subList(0, at).lastOrNull { it.role == MessageRole.USER } ?: return null
    return shareCardLine(asked.toText()).takeIf { it.isNotEmpty() }
}

/** [text] as one quiet line: whitespace folded, cut at a word with "…" past [max] characters. */
internal fun shareCardLine(text: String, max: Int = SHARE_CARD_QUESTION_MAX): String {
    val line = text.replace(WHITESPACE_RUN, " ").trim()
    if (line.length <= max) return line
    val cut = line.lastIndexOf(' ', max).takeIf { it > max / 2 } ?: max
    return line.substring(0, cut).trimEnd() + "…"
}

/**
 * The reply as its share card shows it: no citation markers, and past [max] characters cut at a
 * paragraph (else a word) with "…", closing a code fence the cut left open.
 */
internal fun shareCardAnswer(parts: List<UIMessagePart>, max: Int = SHARE_CARD_ANSWER_MAX): String {
    val text = cleanSpokenText(parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n\n") { it.text }).trim()
    if (text.length <= max) return text
    val cut = text.lastIndexOf("\n\n", max).takeIf { it > max / 2 }
        ?: text.lastIndexOf(' ', max).takeIf { it > max / 2 }
        ?: max
    val kept = text.substring(0, cut).trimEnd()
    var fences = 0
    var at = kept.indexOf("```")
    while (at >= 0) {
        fences++
        at = kept.indexOf("```", at + 3)
    }
    return if (fences % 2 == 1) "$kept\n```\n\n…" else "$kept\n\n…"
}

/** The longest question line on a share card. */
internal const val SHARE_CARD_QUESTION_MAX = 140

/** The most of a reply a share card holds (about a phone screen of serif). */
internal const val SHARE_CARD_ANSWER_MAX = 1_600

private val WHITESPACE_RUN = Regex("""\s+""")

// The marker together with the space before it, so a dropped marker leaves no "word ." gap.
private val MARKER_WITH_SPACE = Regex("""[ \t]*""" + CITATION_MARKER.pattern)
