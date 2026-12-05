package me.rerere.rikkahub.data.intentions

import kotlin.math.ceil
import me.rerere.rikkahub.data.ai.memory.foldForMatch

/**
 * Word matching for cues, on folded text (foldForMatch: "İlqar" reads "ilqar", "Şəbnəm" reads
 * "sebnem"). Words are runs of letters and digits in any script, so "Ali" never meets "Alina".
 */
internal object CueText {

    fun tokens(text: String): List<String> {
        val folded = foldForMatch(text)
        val out = ArrayList<String>()
        val word = StringBuilder()
        var i = 0
        while (i < folded.length) {
            val cp = folded.codePointAt(i)
            if (Character.isLetterOrDigit(cp)) {
                word.appendCodePoint(cp)
            } else if (word.isNotEmpty()) {
                out += word.toString()
                word.setLength(0)
            }
            i += Character.charCount(cp)
        }
        if (word.isNotEmpty()) out += word.toString()
        return out
    }

    /** True when the words of [phrase] appear together, in order, as whole words of [words]. */
    fun containsPhrase(words: List<String>, phrase: List<String>): Boolean {
        if (phrase.isEmpty() || phrase.size > words.size) return false
        for (start in 0..words.size - phrase.size) {
            if (phrase.indices.all { words[start + it] == phrase[it] }) return true
        }
        return false
    }

    /**
     * Like [containsPhrase], but a phrase word of 4+ letters also meets its inflected forms
     * ("dataset" meets "dataseti", "lighthouse" meets "lighthouses").
     */
    fun containsStem(words: List<String>, phrase: List<String>): Boolean {
        if (phrase.isEmpty() || phrase.size > words.size) return false
        for (start in 0..words.size - phrase.size) {
            if (phrase.indices.all { stemMatch(words[start + it], phrase[it]) }) return true
        }
        return false
    }

    /**
     * A lexical mention of [commitmentText] in [message]: most of its content words appear (all of
     * them when it has one or two). Used to stamp that he has the intention in mind.
     */
    fun mentions(message: String, commitmentText: String): Boolean {
        val content = tokens(commitmentText).filter { it.length >= 3 && it !in STOPWORDS }.distinct()
        if (content.isEmpty()) return false
        val words = tokens(message)
        if (words.isEmpty()) return false
        val need = if (content.size <= 2) content.size else ceil(content.size * MENTION_SHARE).toInt()
        val hits = content.count { c -> words.any { stemMatch(it, c) } }
        return hits >= need
    }

    private fun stemMatch(word: String, wanted: String): Boolean =
        word == wanted || (wanted.length >= 4 && word.startsWith(wanted))

    private const val MENTION_SHARE = 0.6

    /** Function words that carry no promise identity (EN / RU / AZ, already folded). */
    private val STOPWORDS = setOf(
        "the", "and", "for", "with", "about", "that", "this", "from", "into", "then", "when", "what",
        "have", "will", "your", "you", "him", "her", "them", "his", "its", "our", "they", "she",
        "что", "это", "как", "для", "про", "его", "она", "они", "мне", "тебе", "надо", "нужно", "при",
        "ile", "ucun", "haqqinda", "men", "sen", "onu", "ona", "bunu", "olan",
    )
}
