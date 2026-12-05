package me.rerere.rikkahub.data.ai.research

import me.rerere.rikkahub.data.repository.cjkBigrams
import java.util.Locale
import kotlin.math.ln

/**
 * Research upgrade R1 - keyword ranking (Okapi BM25) over one run's text units: page passages
 * for the writer, recorded pages for the test bench's replay search. In memory and pure: a run
 * holds a few hundred units at most, so per-unit term counts are the whole index.
 */
internal class Bm25Index(
    units: List<String>,
    private val k1: Double = 1.2,
    private val b: Double = 0.75,
) {
    private val termCounts: List<Map<String, Int>> = units.map { unit ->
        researchTokens(unit).groupingBy { it }.eachCount()
    }
    private val lengths: List<Int> = termCounts.map { it.values.sum() }
    private val averageLength: Double = lengths.average().takeIf { it > 0.0 } ?: 1.0
    private val unitFrequency: Map<String, Int> = HashMap<String, Int>().apply {
        termCounts.forEach { counts -> counts.keys.forEach { term -> merge(term, 1, Int::plus) } }
    }

    val size: Int get() = termCounts.size

    fun scores(query: String): DoubleArray {
        val terms = researchTokens(query).distinct()
        val total = termCounts.size
        return DoubleArray(total) { i ->
            val counts = termCounts[i]
            val norm = k1 * (1 - b + b * lengths[i] / averageLength)
            terms.sumOf { term ->
                val frequency = counts[term] ?: return@sumOf 0.0
                val withTerm = unitFrequency[term] ?: 0
                val idf = ln(1 + (total - withTerm + 0.5) / (withTerm + 0.5))
                idf * frequency * (k1 + 1) / (frequency + norm)
            }
        }
    }

    /** Indices of the best [limit] units that match at least one query term, best first. */
    fun top(query: String, limit: Int): List<Int> =
        scores(query).withIndex()
            .filter { it.value > 0.0 }
            .sortedByDescending { it.value }
            .take(limit)
            .map { it.index }
}

/**
 * Reciprocal rank fusion over several best-first rankings of the same units (k = 60, the
 * constant `mergeSearchResults` uses): a unit ranked high by any ranking competes equally.
 */
internal fun reciprocalRankFusion(rankings: List<List<Int>>, k: Double = 60.0): List<Int> {
    val fused = HashMap<Int, Double>()
    rankings.forEach { ranking ->
        ranking.forEachIndexed { rank, unit -> fused[unit] = (fused[unit] ?: 0.0) + 1.0 / (k + rank) }
    }
    return fused.entries.sortedByDescending { it.value }.map { it.key }
}

private val TOKEN_SPLIT = Regex("[^\\p{L}\\p{N}]+")
private val CONTRACTION_TAIL = Regex("""['’](?:s|t|d|m|ll|re|ve)\b""")

private val RESEARCH_STOPWORDS = setOf(
    "a", "an", "and", "are", "as", "at", "be", "by", "for", "from", "has", "have", "in", "is",
    "it", "its", "of", "on", "or", "that", "the", "this", "to", "was", "were", "what", "which",
    "who", "with", "how", "why", "when", "where", "does", "do", "did", "can",
)

/**
 * Lower-cased words (2+ chars, stopwords dropped, a plural "s" trimmed so "models" meets
 * "model") plus CJK character bigrams for scripts without spaces. Counts matter, so this is a
 * list, unlike the set-valued memory tokenizer.
 */
internal fun researchTokens(text: String): List<String> {
    // Contraction tails go first ("it's", "don't", "I'd"), so a lone letter left over is a real
    // one: "Vitamin C" and "Vitamin D", "Hepatitis B" and "Hepatitis C" used to read as the same.
    // A capital İ lowercases to i plus a combining dot: "İlham" must still meet "ilham".
    val lowered = text.lowercase(Locale.ROOT).replace("\u0307", "").replace(CONTRACTION_TAIL, "")
    val words = lowered.split(TOKEN_SPLIT)
        .filter { it.isNotEmpty() && it !in RESEARCH_STOPWORDS }
        .map { word -> if (word.length > 3 && word.endsWith('s') && !word.endsWith("ss")) word.dropLast(1) else word }
    return words + cjkBigrams(lowered)
}
