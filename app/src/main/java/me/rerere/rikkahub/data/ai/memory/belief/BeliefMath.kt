package me.rerere.rikkahub.data.ai.memory.belief

import me.rerere.rikkahub.data.ai.memory.foldForMatch
import me.rerere.rikkahub.data.db.entity.MemoryEvidenceEntity
import kotlin.math.exp
import kotlin.math.ln

/**
 * Plan 1.4 (section 2) - how sure Axon starts out about a memory, the hedges he uses in English,
 * Russian and Azerbaijani, and confidence from evidence in log-odds. Pure: no database, no Android.
 * The model's own confidence is never an input.
 */
object BeliefMath {

    const val CONF0_OWNER = 0.95
    const val CONF0_SAID = 0.85
    const val CONF0_SAID_WEAK = 0.60
    const val CONF0_SAID_STRONG = 0.40
    const val COMPACTION_PENALTY = 0.10
    const val CONF0_ADVICE = 0.70
    const val CONF0_SEEN = 0.80
    const val CONF0_INFERRED = 0.50
    const val CONF0_DID = 0.70

    const val CONFIDENCE_FLOOR = 0.03
    const val CONFIDENCE_CAP = 0.97

    /** The cap once he has confirmed a belief himself [OWNER_CONFIRMS_FOR_TOP_CAP] times. */
    const val CONFIDENCE_CAP_OWNER = 0.99
    const val OWNER_CONFIRMS_FOR_TOP_CAP = 2

    /** conf0 is kept inside these bounds before log-odds, so no start is certain beyond evidence. */
    private const val CONF0_MIN = 0.01
    private const val CONF0_MAX = 0.99

    // Lower case; folded with foldForMatch when the patterns are built, so "bəlkə" also matches a
    // typed "belke". Words are separated by single spaces (any run of whitespace matches).
    private val STRONG_HEDGES = listOf(
        "maybe", "might", "perhaps", "possibly", "not sure",
        "возможно", "может быть", "не уверен", "не уверена",
        "bəlkə", "ola bilər", "əmin deyiləm",
    )
    private val WEAK_HEDGES = listOf(
        "i think", "probably", "likely", "i guess",
        "наверное", "наверно", "кажется", "думаю", "вроде",
        "deyəsən", "yəqin", "məncə", "ehtimal", "ehtimalla", "ehtimalən",
    )

    private val STRONG_PATTERN = hedgePattern(STRONG_HEDGES)
    private val WEAK_PATTERN = hedgePattern(WEAK_HEDGES)

    private fun hedgePattern(phrases: List<String>): Regex {
        val alternation = phrases.map(::foldForMatch)
            .sortedByDescending { it.length }
            .joinToString("|") { phrase -> phrase.split(' ').joinToString("\\s+") }
        // Whole words only: "possibly" is not in "impossibly", "yəqin" not in "yəqinliklə".
        return Regex("""(?<![\p{L}\p{N}])(?:$alternation)(?![\p{L}\p{N}])""")
    }

    /** His hedge in [text], the strongest one first, with its words exactly as he wrote them. */
    fun hedgeOf(text: String): Hedge? {
        if (text.isBlank()) return null
        val folded = FoldedText.of(text)
        STRONG_PATTERN.find(folded.text)?.let { return Hedge(folded.original(it.range), HedgeStrength.STRONG) }
        WEAK_PATTERN.find(folded.text)?.let { return Hedge(folded.original(it.range), HedgeStrength.WEAK) }
        return null
    }

    /**
     * The starting confidence: his own word (owner) 0.95; said 0.85, 0.60 hedged weakly, 0.40
     * hedged strongly, 0.10 less through a compaction summary; memory_tool with his approval
     * counts as said; accepted advice 0.70; seen in a tool result 0.80; inferred 0.50; did 0.70.
     */
    fun conf0(p: Provenance, hedge: Hedge?): Double {
        if (p.source == BeliefSource.OWNER) return CONF0_OWNER
        if (p.source == BeliefSource.SAID || p.toolSaid) {
            val base = when (hedge?.strength) {
                null -> CONF0_SAID
                HedgeStrength.WEAK -> CONF0_SAID_WEAK
                HedgeStrength.STRONG -> CONF0_SAID_STRONG
            }
            return if (p.viaCompaction) base - COMPACTION_PENALTY else base
        }
        return when (p.source) {
            BeliefSource.ADVICE -> CONF0_ADVICE
            BeliefSource.SEEN -> CONF0_SEEN
            BeliefSource.INFERRED -> CONF0_INFERRED
            BeliefSource.DID -> CONF0_DID
            BeliefSource.OWNER -> CONF0_OWNER
            BeliefSource.SAID -> CONF0_SAID
        }
    }

    /**
     * clamp(sigmoid(logit(conf0) + sum of polarity x weight), 0.03, 0.97); the top is 0.99 once
     * [ownerConfirms] reaches [OWNER_CONFIRMS_FOR_TOP_CAP]. A weight that is not a finite number counts 0.
     */
    fun confidence(conf0: Double, evidence: List<MemoryEvidenceEntity>, ownerConfirms: Int): Double {
        val start = if (conf0.isNaN()) 0.5 else conf0.coerceIn(CONF0_MIN, CONF0_MAX)
        val shift = evidence.sumOf { e -> if (e.weight.isFinite()) e.polarity.coerceIn(-1, 1) * e.weight else 0.0 }
        val cap = if (ownerConfirms >= OWNER_CONFIRMS_FOR_TOP_CAP) CONFIDENCE_CAP_OWNER else CONFIDENCE_CAP
        return sigmoid(logit(start) + shift).coerceIn(CONFIDENCE_FLOOR, cap)
    }

    private fun logit(p: Double): Double = ln(p / (1.0 - p))

    private fun sigmoid(x: Double): Double = 1.0 / (1.0 + exp(-x))

    /**
     * [source] folded for matching, with each folded character pointing back at the characters it
     * came from, so a match is returned in his own spelling ("Bəlkə", not "belke").
     */
    private class FoldedText(val text: String, private val source: String, private val starts: IntArray, private val ends: IntArray) {

        fun original(range: IntRange): String = source.substring(starts[range.first], ends[range.last])

        companion object {
            fun of(source: String): FoldedText {
                if (source.all { it.code < 0x80 }) {
                    return FoldedText(source.lowercase(), source, IntArray(source.length) { it }, IntArray(source.length) { it + 1 })
                }
                val folded = StringBuilder(source.length)
                val starts = ArrayList<Int>(source.length)
                val ends = ArrayList<Int>(source.length)
                var i = 0
                while (i < source.length) {
                    val next = i + Character.charCount(source.codePointAt(i))
                    val piece = foldForMatch(source.substring(i, next))
                    repeat(piece.length) {
                        starts.add(i)
                        ends.add(next)
                    }
                    folded.append(piece)
                    i = next
                }
                return FoldedText(folded.toString(), source, starts.toIntArray(), ends.toIntArray())
            }
        }
    }
}
