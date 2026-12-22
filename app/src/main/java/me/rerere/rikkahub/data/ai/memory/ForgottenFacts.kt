package me.rerere.rikkahub.data.ai.memory

import me.rerere.rikkahub.data.repository.MEMORY_SUBJECT_STOPWORDS
import me.rerere.rikkahub.data.repository.memoryQueryTokens
import me.rerere.rikkahub.data.repository.tokenHits

/** Most deleted memories named to one model call (the nightly profile build, a compaction's distillation). */
internal const val MAX_DELETED_FACTS_NAMED = 20

/** Between two sentences (a dot inside "5.5" ends none), or after a line break. */
private val SENTENCE_BREAK = Regex("(?<=[.!?])(?=\\s)|(?<=\\n)")

/** [text] cut into its sentences; joined again they are [text]. */
internal fun sentencesOf(text: String): List<String> = text.split(SENTENCE_BREAK)

/** The words of a memory that carry its fact: no function words, none of the house style ("User likes ..."). */
internal fun factWords(text: String): Set<String> = memoryQueryTokens(text).toSet() - MEMORY_SUBJECT_STOPWORDS

/** Whether [word] is among these, a grammatical ending apart ("Мюнхен" / "Мюнхене"). */
internal fun Set<String>.holdsWord(word: String): Boolean = tokenHits(word, this)

/** What a memory he deleted said, sentence by sentence, against the fact words of each memory that is left ([kept]). */
internal fun forgottenFacts(deleted: String, kept: List<Set<String>>): List<ForgottenFact> =
    sentencesOf(deleted).filter { factWords(it).isNotEmpty() }.map { ForgottenFact(it, kept) }

/**
 * One sentence of a deleted memory, for finding its copies. Only words no memory that is left uses
 * count: a name or a city he still has a memory about is no reason to take anything out.
 */
internal class ForgottenFact(sentence: String, private val kept: List<Set<String>>) {
    private val words = factWords(sentence)
    private val own = words.filterNot { isKept(it) }
    private val saidByKept = kept.any { row -> words.all { row.holdsWord(it) } }

    private fun isKept(word: String): Boolean = kept.any { it.holdsWord(word) }

    /**
     * Whether [text] says it: it holds half of the words only the deleted memory used, or two of them
     * that are half of what [text] says beyond the memories left, or all the deleted memory said when
     * no memory left says all of that.
     */
    fun isSaidIn(text: String): Boolean {
        val said = factWords(text)
        val hits = own.count { said.holdsWord(it) }
        if (hits > 0 && hits * 2 >= own.size) return true
        if (hits >= 2 && hits * 2 >= said.count { !isKept(it) }) return true
        return words.size >= 2 && !saidByKept && words.all { said.holdsWord(it) }
    }
}
