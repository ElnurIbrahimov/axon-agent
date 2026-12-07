package me.rerere.rikkahub.room

import java.text.Normalizer
import java.util.Locale

/**
 * Whether a reply says what an earlier one already said. On @everyone several agents answer the
 * same question without seeing each other, and a member taking its turn may still repeat what it
 * read; a near-copy collapses into "Rex agrees" under the first reply instead of a second bubble
 * (the "agrees" labels, [RoomIndependence]). Cheap (no model call): word overlap plus 5-character
 * shingles, with two guards that keep real disagreements apart: different numbers ("5 km" vs
 * "50 km") or a negation on one side only are never duplicates.
 */
object RoomSimilarity {

    private val NEGATIONS = setOf(
        "not", "no", "never", "don't", "doesn't", "isn't", "won't", "can't", "cannot", "dont", "doesnt", "isnt",
        "wont", "cant", "deyil", "yox", "heç", "не", "нет", "никогда", "değil", "hayır", "yok", "asla",
    )
    private val NUMBER = Regex("\\d+(?:[.,]\\d+)?%?")
    private val CODE = Regex("```[\\s\\S]*?```")
    private val MENTION = Regex("@\\S+")
    private val MARKUP = Regex("[*_`#>~|]")

    /** [strip]: member and owner names, which every reply may use without being a copy. */
    fun isNearDuplicate(newer: String, earlier: String, strip: Collection<String> = emptyList()): Boolean {
        val a = normalize(newer, strip)
        val b = normalize(earlier, strip)
        if (a.isBlank() || b.isBlank()) return false
        if (NUMBER.findAll(a).map { it.value }.toSet() != NUMBER.findAll(b).map { it.value }.toSet()) return false
        val ta = tokens(a)
        val tb = tokens(b)
        if (ta.any { it in NEGATIONS } != tb.any { it in NEGATIONS }) return false
        val sa = ta.toSet()
        val sb = tb.toSet()
        if (sa.size <= 3) return sa == sb
        val word = jaccard(sa, sb)
        val contain = sa.count { it in sb }.toDouble() / sa.size
        val chars = jaccard(shingles(a), shingles(b))
        return word >= WORD_J || chars >= CHAR_J || (contain >= CONTAIN && sa.size <= sb.size)
    }

    /**
     * The meaning-level tier, for paraphrases the word overlap misses ("Gabala is the best pick,
     * it's close" / "I'd go with Gabala: short drive"). [cosine] is the two replies' embedding
     * similarity. The same guards as [isNearDuplicate] come first, because embeddings put "open on
     * Monday" and "not open on Monday" close together: different numbers or a negation on one side
     * only are never a repeat. Embeddings also put "Gabala is best" and "Sheki is best" close, so a
     * capitalised word the earlier reply never used (a place, a name, a product) means a different
     * point. A reply much longer than the earlier one likely adds something. Erring towards
     * "different" is the point: a folded repeat hides a reply, a missed one only shows it.
     */
    fun isSemanticRepeat(newer: String, earlier: String, cosine: Double, strip: Collection<String> = emptyList()): Boolean {
        if (cosine < SEMANTIC_COSINE) return false
        if (social(newer, earlier)) return false
        val a = normalize(newer, strip)
        val b = normalize(earlier, strip)
        if (a.isBlank() || b.isBlank()) return false
        if (NUMBER.findAll(a).map { it.value }.toSet() != NUMBER.findAll(b).map { it.value }.toSet()) return false
        val ta = tokens(a)
        val tb = tokens(b)
        if (ta.size < MIN_FOLD_WORDS) return false
        if (ta.any { it in NEGATIONS } != tb.any { it in NEGATIONS }) return false
        if (ta.size > tb.size * LONGER_MAX) return false
        val known = earlier.lowercase(Locale.ROOT)
        val names = strip.map { it.trim().lowercase(Locale.ROOT) }.filter { it.isNotEmpty() }
        return capitalized(newer).none { word -> word !in known && names.none { word in it } }
    }

    /**
     * Whether a reply folds under an earlier one as "agrees" ([isNearDuplicate]): only content said
     * again. A greeting, a laugh, a thank-you or a line under [MIN_FOLD_WORDS] words never folds:
     * two members saying "Hey Sam!" is chat, not a repeat.
     */
    fun folds(newer: String, earlier: String, strip: Collection<String> = emptyList()): Boolean {
        if (social(newer, earlier) || tokens(normalize(newer, strip)).size < MIN_FOLD_WORDS) return false
        return isNearDuplicate(newer, earlier, strip)
    }

    /** Greetings, laughs and thank-yous ([folds]). */
    private fun social(newer: String, earlier: String): Boolean =
        listOf(newer, earlier).any { RoomAck.startsSocial(it) || RoomAck.isAckOnly(it) }

    /** Words of four or more letters written with a capital first letter, lowercased. */
    private fun capitalized(text: String): List<String> {
        val out = mutableListOf<String>()
        val word = StringBuilder()
        fun flush() {
            if (word.length >= 4 && word.first().isUpperCase()) out += word.toString().lowercase(Locale.ROOT)
            word.clear()
        }
        for (c in text) {
            if (c.isLetter() || c == '\'' || c == '-') word.append(c) else flush()
        }
        flush()
        return out
    }

    /** Cosine similarity of two vectors of one model; 0 when they cannot be compared. */
    fun cosine(a: FloatArray, b: FloatArray): Double {
        if (a.isEmpty() || a.size != b.size) return 0.0
        var dot = 0.0
        var na = 0.0
        var nb = 0.0
        for (i in a.indices) {
            dot += a[i] * b[i]
            na += a[i] * a[i]
            nb += b[i] * b[i]
        }
        if (na == 0.0 || nb == 0.0) return 0.0
        return dot / (kotlin.math.sqrt(na) * kotlin.math.sqrt(nb))
    }

    internal fun normalize(text: String, strip: Collection<String>): String {
        var s = Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase(Locale.ROOT).replace("\u0307", "")
        s = CODE.replace(s, " ")
        s = MENTION.replace(s, " ")
        s = MARKUP.replace(s, " ")
        strip.map { it.trim().lowercase(Locale.ROOT) }.filter { it.isNotEmpty() }.forEach { s = s.replace(it, " ") }
        // Letters in any script stay (a regex word class is ASCII-only on the desktop JVM).
        s = s.map { c -> if (c.isLetterOrDigit() || c.isWhitespace() || c in ".,%'") c else ' ' }.joinToString("")
        // Sentence dots and commas go; those inside a number stay ("9.5", "1,200").
        s = s.replace(Regex("(?<!\\d)[.,]|[.,](?!\\d)"), " ")
        return s.replace(Regex("\\s+"), " ").trim()
    }

    private fun tokens(s: String): List<String> = s.split(' ').filter { it.isNotEmpty() }

    private fun shingles(s: String): Set<String> =
        if (s.length < SHINGLE) setOf(s) else (0..s.length - SHINGLE).mapTo(HashSet()) { s.substring(it, it + SHINGLE) }

    private fun <T> jaccard(a: Set<T>, b: Set<T>): Double {
        if (a.isEmpty() && b.isEmpty()) return 1.0
        val inter = a.count { it in b }
        return inter.toDouble() / (a.size + b.size - inter)
    }

    private const val WORD_J = 0.70
    private const val CHAR_J = 0.60
    private const val CONTAIN = 0.85
    private const val SHINGLE = 5

    /** A reply shorter than this (in words, names left out) is never folded: only content repeats. */
    private const val MIN_FOLD_WORDS = 5

    /** Embedding cosine at or above which two short chat replies say the same thing. */
    const val SEMANTIC_COSINE = 0.90

    /** A reply this many times longer than the earlier one (in words) is never folded into it. */
    private const val LONGER_MAX = 1.6
}
