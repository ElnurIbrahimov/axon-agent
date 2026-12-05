package me.rerere.rikkahub.data.ai.memory

import me.rerere.rikkahub.data.model.AssistantMemory
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * M7h - memories out and in. Export writes the pool as a Markdown file a person can read (grouped by
 * kind, each with its dates); import reads pasted notes a few lines at a time through the same
 * extractor the chats use, and nothing is saved until the owner ticks it.
 */

/** Kinds in the order the export lists them; anything else comes last under "Other". */
private val EXPORT_ORDER = listOf("preference", "person", "fact", "event", "project", "procedure", "decision")

internal fun memoriesMarkdown(memories: List<AssistantMemory>, title: String, today: LocalDate, zone: ZoneId = ZoneId.systemDefault()): String =
    buildString {
        appendLine("# $title")
        appendLine()
        appendLine("Exported $today · ${memories.size} memories")
        val live = memories.filter { it.content.isNotBlank() && INSIGHT_TAG !in tagList(it.tags) }
        val byKind = live.groupBy { memoryKindOf(it.tags) }
        (EXPORT_ORDER.map { it as String? } + listOf(null)).forEach { kind ->
            val rows = byKind[kind].orEmpty() + if (kind == null) byKind.filterKeys { it != null && it !in EXPORT_ORDER }.values.flatten() else emptyList()
            if (rows.isEmpty()) return@forEach
            appendLine()
            appendLine("## " + (kind?.replaceFirstChar { it.uppercase() } ?: "Other"))
            rows.sortedByDescending { it.updatedAt ?: it.createdAt ?: 0L }.forEach { row ->
                val notes = listOfNotNull(
                    memoryEventDate(row.tags)?.let { "on $it" },
                    (row.updatedAt ?: row.createdAt)?.let { "as of " + Instant.ofEpochMilli(it).atZone(zone).toLocalDate() },
                    "may be outdated".takeIf { isSuspectStale(row.tags) },
                    "archived".takeIf { isArchivedMemory(row.tags) },
                    "pinned".takeIf { row.pinned },
                ) + userTags(row.tags).map { "#$it" }
                append("- ").append(row.content.replace(Regex("\\s+"), " ").trim())
                if (notes.isNotEmpty()) append(" _(").append(notes.joinToString(", ")).append(")_")
                appendLine()
            }
        }
    }

/** Lines per piece the extractor reads (it returns at most three memories per call). */
internal const val IMPORT_LINES_PER_PIECE = 3

/** Most pieces one import reads. */
internal const val IMPORT_MAX_PIECES = 20

/** Pasted notes in pieces of a few non-blank lines each, each under the extractor's input cap. */
internal fun importPieces(text: String): List<String> =
    text.lines().map { it.trim().trimStart('-', '*', '•', ' ') }.filter { it.isNotEmpty() }
        .chunked(IMPORT_LINES_PER_PIECE) { it.joinToString("\n") }
        .map { it.take(EXTRACTION_INPUT_MAX_CHARS) }
        .take(IMPORT_MAX_PIECES)

/** The extraction prompt for one pasted piece: the owner's own notes about themselves. */
internal fun importPrompt(piece: String, existing: List<Pair<Int, String>> = emptyList()): String =
    buildMemoryExtractionPrompt("User (pasting notes about themselves to be remembered):\n$piece", existing)
