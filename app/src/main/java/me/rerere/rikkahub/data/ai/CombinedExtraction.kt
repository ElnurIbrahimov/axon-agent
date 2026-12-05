package me.rerere.rikkahub.data.ai

import java.time.ZoneId
import java.time.ZonedDateTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonObject
import me.rerere.rikkahub.data.ai.memory.EXTRACTION_MAX_CHARS
import me.rerere.rikkahub.data.ai.memory.LONG_MEMORY_MARKER
import me.rerere.rikkahub.data.ai.memory.MemoryOp
import me.rerere.rikkahub.data.ai.memory.OFFER_LABEL_ALLOWANCE
import me.rerere.rikkahub.data.ai.memory.appendContradictedNote
import me.rerere.rikkahub.data.ai.memory.appendMemoryExtractionRules
import me.rerere.rikkahub.data.ai.memory.parseExtractionOps
import me.rerere.rikkahub.data.commitments.CommitmentDraft
import me.rerere.rikkahub.data.commitments.appendCommitmentExtractionRules
import me.rerere.rikkahub.data.commitments.parseCommitments

/**
 * Single-call post-turn extraction.
 *
 * The standalone memory and commitment extractors each sent the SAME exchange text to the
 * SAME aux model with two different prompts - two full round-trips per completed turn.
 * When both gates are on, [buildCombinedExtractionPrompt] asks for both outputs in one
 * reply (the rule blocks are shared with the standalone prompts, so their wording can
 * never drift), and [parseCombinedExtraction] splits the reply back into the exact types
 * each writer already understands.
 */
internal fun buildCombinedExtractionPrompt(
    exchange: String,
    existing: List<Pair<Int, String>> = emptyList(),
    now: ZonedDateTime = ZonedDateTime.now(),
): String = buildString {
    appendLine("Extract TWO things from this exchange: (1) long-term memories about the USER,")
    appendLine("and (2) COMMITMENTS the user made. Reply with ONLY a JSON object of the form")
    appendLine("{\"memories\":{\"ops\":[...]},\"commitments\":[...]} and nothing else. Either list may be empty.")
    appendLine()
    appendLine("Memories rules:")
    appendMemoryExtractionRules(now.toLocalDate())
    appendLine()
    appendLine("Commitments rules:")
    appendCommitmentExtractionRules(now)
    if (existing.isNotEmpty()) {
        appendLine()
        appendLine("Existing memories (for update decisions):")
        // Same note as the memory-only prompt: a long memory is shown cut and may not be updated.
        if (existing.any { it.second.endsWith(LONG_MEMORY_MARKER) }) {
            appendLine("Entries ending in \"(long; read-only)\" are shown cut: never update them; add a new memory instead.")
        }
        appendContradictedNote(existing)
        existing.forEach { (id, content) ->
            // The labels ride on top of the text, so the text itself is never cut.
            appendLine("- id=$id: ${content.take(EXTRACTION_MAX_CHARS + OFFER_LABEL_ALLOWANCE)}")
        }
    }
    appendLine()
    appendLine("Exchange:")
    append(exchange)
}

/**
 * Parse a combined reply into (memory ops, commitment drafts). Fence-tolerant like the
 * standalone parsers; never throws; a malformed half degrades to an empty list while the
 * other half still parses.
 */
internal fun parseCombinedExtraction(
    raw: String,
    nowMs: Long = System.currentTimeMillis(),
    zone: ZoneId = ZoneId.systemDefault(),
): Pair<List<MemoryOp>, List<CommitmentDraft>> {
    val emptyPair = emptyList<MemoryOp>() to emptyList<CommitmentDraft>()
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return emptyPair
    val unfenced = if (trimmed.startsWith("```")) {
        val body = trimmed.removePrefix("```json").removePrefix("```")
        val end = body.indexOf("```")
        (if (end >= 0) body.substring(0, end) else body).trim()
    } else {
        trimmed
    }
    val start = unfenced.indexOf('{')
    val end = unfenced.lastIndexOf('}')
    if (start < 0 || end <= start) return emptyPair
    val root = runCatching {
        Json.parseToJsonElement(unfenced.substring(start, end + 1)).jsonObject
    }.getOrNull() ?: return emptyPair
    val memories = root["memories"]?.toString()?.let(::parseExtractionOps).orEmpty()
    val commitments = (root["commitments"] as? JsonArray)
        ?.let { arr -> parseCommitments("{\"commitments\":$arr}", nowMs, zone) }
        .orEmpty()
    return memories to commitments
}
