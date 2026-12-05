package me.rerere.rikkahub.data.artifact

/** The longest artifact an edit may return (the viewer's cache holds about this much). */
internal const val MAX_REVISION_CHARS = 60_000

/**
 * The request to the model: the whole document, the instruction, and (when the owner selected
 * part of the page) that part's visible text, so the model changes only what was meant.
 */
internal fun buildEditPrompt(kind: String, document: String, selection: String?, instruction: String): String = buildString {
    append("You are editing one ").append(kind.uppercase()).append(" document.\n")
    if (selection.isNullOrBlank()) {
        append("Apply the instruction to the document as a whole.\n")
    } else {
        append("Apply the instruction only to the part of the document that renders as the selected text below; ")
        append("leave everything else exactly as it is.\n")
    }
    append("Reply with the complete updated document and nothing else: no explanation, no code fences.\n\n")
    append("Instruction:\n").append(instruction.trim()).append("\n\n")
    if (!selection.isNullOrBlank()) {
        append("Selected text (as shown on screen):\n<<<\n").append(selection.trim()).append("\n>>>\n\n")
    }
    append("Document:\n<<<\n").append(document).append("\n>>>\n")
}

private val FENCE = Regex("```[a-zA-Z0-9_-]*\\n([\\s\\S]*?)\\n```")

/** The document out of the model's reply: the largest fenced block if it used fences, else the reply. */
internal fun extractRevisedDocument(reply: String): String {
    val blocks = FENCE.findAll(reply).map { it.groupValues[1] }.toList()
    return (blocks.maxByOrNull { it.length } ?: reply).trim()
}

/** Why a revision can't be kept, or [Ok]. */
internal enum class RevisionCheck { Ok, Empty, Unchanged, KindChanged, TooLong, Truncated }

internal fun validateRevision(kind: String, original: String, revised: String): RevisionCheck {
    val text = revised.trim()
    val lower = text.lowercase()
    return when {
        text.isEmpty() -> RevisionCheck.Empty
        text == original.trim() -> RevisionCheck.Unchanged
        text.length > MAX_REVISION_CHARS -> RevisionCheck.TooLong
        kind.equals("svg", ignoreCase = true) && "<svg" !in lower -> RevisionCheck.KindChanged
        kind.equals("html", ignoreCase = true) && "<svg" in lower.take(60) && "<html" !in lower && "<body" !in lower ->
            RevisionCheck.KindChanged
        kind.equals("svg", ignoreCase = true) && "</svg>" !in lower -> RevisionCheck.Truncated
        kind.equals("html", ignoreCase = true) && "<html" in lower && "</html>" !in lower -> RevisionCheck.Truncated
        else -> RevisionCheck.Ok
    }
}

/** Lines added and removed, counted as a multiset difference (order changes count as both). */
internal fun lineDiff(old: String, new: String): Pair<Int, Int> {
    val before = old.lines().groupingBy { it }.eachCount().toMutableMap()
    var added = 0
    for (line in new.lines()) {
        val left = before[line] ?: 0
        if (left > 0) before[line] = left - 1 else added++
    }
    return added to before.values.sum()
}
