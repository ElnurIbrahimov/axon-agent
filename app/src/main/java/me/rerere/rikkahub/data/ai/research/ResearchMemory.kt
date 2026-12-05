package me.rerere.rikkahub.data.ai.research

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeParseException
import java.time.temporal.ChronoUnit
import me.rerere.rikkahub.data.db.entity.ResearchRunEntity

/** Phase 5 - an earlier report on the same topic, as the next run sees it. */
data class PriorReport(val runId: String, val date: String, val question: String, val digest: String)

private val QUESTION_STOPWORDS = setOf(
    "the", "and", "for", "with", "what", "how", "why", "when", "which", "who", "does", "are", "is", "was",
    "of", "in", "on", "to", "a", "an", "about", "from", "that", "this", "best", "latest", "new",
)

private fun questionWords(text: String): Set<String> =
    text.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length >= 3 && it !in QUESTION_STOPWORDS }.toSet()

/** Share of content words two questions have in common (Jaccard). */
internal fun questionOverlap(a: String, b: String): Double {
    val wa = questionWords(a)
    val wb = questionWords(b)
    if (wa.isEmpty() || wb.isEmpty()) return 0.0
    return (wa intersect wb).size.toDouble() / (wa union wb).size
}

/** A search whose words overlap an earlier one this much is a repeat even when it adds a word. */
internal const val REPEAT_QUERY_OVERLAP = 0.9

/** A search's words, filler words aside: numbers and single letters stay ("iPhone 15" vs "16", "vitamin b" vs "c"). */
private fun queryWords(text: String): Set<String> =
    text.lowercase().split(Regex("[^\\p{L}\\p{N}]+"))
        .filter { word -> word.isNotEmpty() && word !in QUESTION_STOPWORDS }
        .toSet()

/** Whether [query] repeats [earlier]: the same words in any order, nothing it adds, or nearly the same words. */
private fun repeats(query: String, earlier: String): Boolean {
    if (query.equals(earlier, ignoreCase = true)) return true
    val words = queryWords(query)
    val before = queryWords(earlier)
    if (words.isEmpty() || before.isEmpty()) return false
    if (before.containsAll(words)) return true
    return (words intersect before).size.toDouble() / (words union before).size >= REPEAT_QUERY_OVERLAP
}

/**
 * [candidates] without the searches that repeat one already run in [tried] (or a candidate kept
 * just before them). Agents that re-run near-identical searches answer worse and spend their
 * time in a long tail of rounds that find nothing new.
 */
internal fun freshQueries(candidates: List<String>, tried: Collection<String>): List<String> {
    val seen = tried.map { it.trim() }.toMutableList()
    val kept = mutableListOf<String>()
    for (candidate in candidates) {
        val query = candidate.trim()
        if (query.isEmpty()) continue
        if (seen.none { repeats(query, it) }) {
            kept += query
            seen += query
        }
    }
    return kept
}

/** The line a follow-up prompt carries so the model looks somewhere new; empty when nothing ran yet. */
internal fun alreadySearchedLine(tried: List<String>): String =
    if (tried.isEmpty()) "" else "Already searched (do not repeat; try a different angle): " + tried.joinToString(" | ") { it.trim() }

private val CITATION = Regex("""\[citation,[^\]]*]\([^)]*\)""")

private fun section(report: String, heading: String): String? {
    val start = report.indexOf("\n## $heading").takeIf { it >= 0 }?.plus(1)
        ?: report.takeIf { it.startsWith("## $heading") }?.let { 0 }
        ?: return null
    val bodyStart = report.indexOf('\n', start).takeIf { it >= 0 } ?: return null
    val end = report.indexOf("\n## ", bodyStart).takeIf { it >= 0 } ?: report.length
    return report.substring(bodyStart, end).trim()
}

/** What an earlier report concluded: its claim map when it has one, else its answer. */
internal fun priorDigest(reportMd: String): String? {
    val body = section(reportMd, "Claim map") ?: section(reportMd, "Answer") ?: return null
    return body.replace(CITATION, "").replace(Regex("[ \\t]+"), " ").trim().take(1_200).takeIf { it.length >= 20 }
}

/**
 * Phase 5 - research memory: the newest finished report whose question matches this one closely
 * enough (the same question for a living report, or a close rewording).
 */
internal fun pickPriorReport(
    runs: List<ResearchRunEntity>,
    question: String,
    excludeId: String,
    zone: ZoneId = ZoneId.systemDefault(),
): PriorReport? =
    runs.asSequence()
        .filter { it.id != excludeId && it.status == ResearchRunEntity.STATUS_SUCCEEDED && !it.reportMd.isNullOrBlank() }
        .filter { questionOverlap(it.question, question) >= 0.6 }
        .sortedByDescending { it.createdAt }
        .firstNotNullOfOrNull { run ->
            priorDigest(run.reportMd!!)?.let { digest ->
                PriorReport(run.id, Instant.ofEpochMilli(run.createdAt).atZone(zone).toLocalDate().toString(), run.question, digest)
            }
        }

internal const val WHAT_CHANGED_HEADING = "What changed since"
internal const val NO_MATERIAL_CHANGE = "No material change."

/** The writer's note that turns a repeat run into a "what changed" report. */
internal fun priorReportNote(prior: PriorReport): String =
    "The owner's earlier report on this topic (${prior.date}, question: \"${promptLine(prior.question)}\") concluded: " +
        promptLine(prior.digest) +
        " Right after '## Answer', add '## $WHAT_CHANGED_HEADING ${prior.date}': what is new, different or no longer true " +
        "compared with that report, citing the facts. If nothing material changed, write exactly '$NO_MATERIAL_CHANGE' there " +
        "(these English words, whatever language the report is in), with no citation."

/**
 * Whether a report found material change since the earlier one: null when it has no
 * "what changed" section (no earlier report), false when it says there was none. A change must
 * cite what is new: a section with no citation (a "nothing changed" in Russian or reworded, or one
 * the sentence check emptied) is no change, whatever its wording.
 */
internal fun reportChanged(reportMd: String): Boolean? {
    val start = reportMd.indexOf("## $WHAT_CHANGED_HEADING").takeIf { it >= 0 } ?: return null
    val bodyStart = reportMd.indexOf('\n', start).takeIf { it >= 0 } ?: return false
    val bodyEnd = reportMd.indexOf("\n## ", bodyStart).takeIf { it >= 0 } ?: reportMd.length
    val body = reportMd.substring(bodyStart, bodyEnd).trim()
    if (body.startsWith(NO_MATERIAL_CHANGE.removeSuffix("."), ignoreCase = true)) return false
    return CITATION.containsMatchIn(body)
}

/**
 * The date window a living report's re-run searches in: the smallest one reaching back to the
 * earlier report's date ([since], yyyy-MM-dd), so the run looks for what appeared since then. Null
 * (no window) when there is no earlier report or it is over a year old.
 */
internal fun windowSince(since: String?, today: LocalDate): String? {
    if (since == null) return null
    val date = try {
        LocalDate.parse(since)
    } catch (_: DateTimeParseException) {
        return null
    }
    val days = ChronoUnit.DAYS.between(date, today)
    return when {
        days < 0 -> null
        days <= 1 -> "day"
        days <= 7 -> "week"
        days <= 31 -> "month"
        days <= 365 -> "year"
        else -> null
    }
}

/** Phase 5 - the answer as plain speech: the '## Answer' section without citations or markup. */
fun spokenSummary(reportMd: String): String? =
    section(reportMd, "Answer")
        ?.replace(CITATION, "")
        ?.replace(Regex("[*_`#>|]"), "")
        ?.replace(Regex("\\s+"), " ")
        ?.replace(Regex(" +([.,;:])"), "$1")
        ?.trim()
        ?.take(1_500)
        ?.takeIf { it.length > 20 }
