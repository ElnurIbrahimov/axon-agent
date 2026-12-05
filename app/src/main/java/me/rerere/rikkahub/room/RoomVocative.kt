package me.rerere.rikkahub.room

import java.text.Normalizer
import java.util.Locale
import kotlin.uuid.Uuid

/**
 * The members the owner talks TO by name, without an @: "Leoni?", "leonie, what do you think",
 * "hey Marianne", "good night Vera". People in a group chat address each other like that, and a
 * room that only heard "@Leonie" let the host answer for her.
 *
 * A name counts where people put a name they are calling: the first words of the message (after a
 * "hey"/"ok"/"so"), its last words, or anywhere in a message of three words or fewer. A first name
 * of four letters or more also matches with one letter off ("Leoni" for "Leonie"), but only when
 * exactly one member is that close, and a one-letter-off name only counts at a calling mark, at the
 * end, or after a hello ("Leoni?", "hey Leoni"), never as a common word ("have" is not Hale).
 *
 * The whole group is called the same way: "you guys", "you two", "both of you" anywhere, and
 * "everyone" / "guys" where a name would call someone ([toEveryone]).
 */
object RoomVocative {

    /** Words people put before a name they call: skipped when looking for the name at the start. */
    private val LEAD_INS = setOf(
        "hey", "hi", "hello", "hiya", "yo", "oi", "ok", "okay", "so", "and", "but", "oh", "ah", "um", "hmm",
        "dear", "well", "good", "morning", "evening", "night", "afternoon", "thanks", "thank", "you", "sorry",
        "salam", "privet", "привет", "эй", "ну", "selam", "merhaba",
    )

    /** Second-person plurals: they talk to the whole group wherever they sit. */
    private val GROUP_PHRASES = listOf(
        "you guys", "you two", "you three", "you both", "both of you", "all of you", "you all", "y all", "yall",
        "hamınız", "hepiniz", "вы все", "вы оба", "вы двое",
    ).map { it.split(' ') }

    /** Words that call the whole group, but only where a name would call someone ("out with the guys" does not). */
    private val GROUP_WORDS = setOf("everyone", "everybody", "guys", "folks")

    private val WORD = Regex("[\\p{L}\\p{M}\\p{N}_]+")
    private val NOT_WORD = Regex("[^\\p{L}\\p{N}_]+")

    private const val SHORT_MESSAGE_WORDS = 3
    private const val FUZZY_MIN = 4

    /** A member called by name in a text: the name runs from [start] to [end] (exclusive). */
    data class Call(val member: Uuid, val start: Int, val end: Int)

    /** Members called by name in [text], in the order they appear, without duplicates. */
    fun addressed(text: String, members: List<Uuid>, names: Map<Uuid, String>): List<Uuid> =
        calls(text, members, names).map { it.member }

    /** Each member called by name in [text], where its name first sits, in text order. */
    fun calls(text: String, members: List<Uuid>, names: Map<Uuid, String>): List<Call> {
        val words = words(text)
        if (words.isEmpty()) return emptyList()
        val roster = members.mapNotNull { id ->
            val full = words(names[id].orEmpty()).map { it.key }
            if (full.isEmpty()) null else Named(id, full)
        }
        if (roster.isEmpty()) return emptyList()
        val keys = words.map { it.key }
        val found = LinkedHashMap<Uuid, Call>()
        spots(keys).forEach { at ->
            match(keys, at, roster, guess = mayGuess(text, words, at))
                ?.let { (id, size) -> found.getOrPut(id) { Call(id, words[at].start, words[at + size - 1].end) } }
        }
        return found.values.toList()
    }

    /**
     * One letter off is a guess only before , ? ! :, as the last word, or right after a hello —
     * never a common word, and not just because the message is short ("hele yox", "Sora 2").
     */
    private fun mayGuess(text: String, words: List<Word>, at: Int): Boolean {
        if (words[at].key in COMMON_WORDS) return false
        if (at == words.lastIndex) return true
        val next = text.substring(words[at].end, words[at + 1].start).trimStart().firstOrNull()
        if (next != null && next in CALL_MARKS) return true
        return at > 0 && words[at - 1].key in HELLOS
    }

    private val CALL_MARKS = setOf(',', '?', '!', ':', '，', '？', '！')
    private val HELLOS = setOf(
        "hey", "hi", "hello", "hiya", "yo", "oi", "dear", "there", "morning", "evening", "night", "afternoon", "thanks",
        "thx", "bye", "salam", "privet", "привет", "эй", "пока", "selam", "merhaba",
    )

    /**
     * [text] with every name it calls blanked out, an "@" before it included: what is left is what
     * he says to them ("thanks Leoni" -> "thanks").
     */
    fun withoutCalls(text: String, members: List<Uuid>, names: Map<Uuid, String>): String {
        val calls = calls(text, members, names)
        if (calls.isEmpty()) return text
        val out = StringBuilder(text)
        calls.forEach { call ->
            val from = if (text.getOrNull(call.start - 1) == '@') call.start - 1 else call.start
            for (i in from until call.end) out.setCharAt(i, ' ')
        }
        return out.toString()
    }

    /** [text] talks to the whole group: "what do you guys think", "good night everyone", "Everyone, …". */
    fun toEveryone(text: String): Boolean {
        val words = words(text)
        if (words.isEmpty()) return false
        val keys = words.map { it.key }
        if (keys.indices.any { at -> GROUP_PHRASES.any { phrase -> startsAt(keys, at, phrase) } }) return true
        if (keys.size <= SHORT_MESSAGE_WORDS) return keys.any { it in GROUP_WORDS }
        if (keys[firstSpoken(keys)] in GROUP_WORDS) return true
        // The last word after a comma or a greeting ("…, guys?", "thanks so much everyone").
        val last = keys.lastIndex
        return keys[last] in GROUP_WORDS &&
            (keys[last - 1] in LEAD_INS || text.substring(words[last - 1].end, words[last].start).contains(','))
    }

    private class Named(val id: Uuid, val words: List<String>) {
        val first: String get() = words.first()
    }

    private class Word(val key: String, val start: Int, val end: Int)

    /** Where a called name may start: anywhere in a short message, else its first and last words. */
    private fun spots(keys: List<String>): List<Int> {
        if (keys.size <= SHORT_MESSAGE_WORDS) return keys.indices.toList()
        val start = firstSpoken(keys)
        // The first word after the lead-ins (and the one after it, for "hey there Leonie"),
        // and the last two words ("what do you think, Leonie" / "…Leonie Whitfield").
        return listOf(start, start + 1, keys.size - 2, keys.size - 1).filter { it in keys.indices }.distinct().sorted()
    }

    private fun firstSpoken(keys: List<String>): Int = keys.indexOfFirst { it !in LEAD_INS }.takeIf { it >= 0 } ?: 0

    private fun startsAt(keys: List<String>, at: Int, phrase: List<String>): Boolean =
        at + phrase.size <= keys.size && phrase.indices.all { keys[at + it] == phrase[it] }

    /**
     * The one member whose name starts at [at], and how many words it takes: full name, first name,
     * or, when [guess], a first name one letter off.
     */
    private fun match(words: List<String>, at: Int, roster: List<Named>, guess: Boolean): Pair<Uuid, Int>? {
        roster.filter { it.words.size > 1 && startsAt(words, at, it.words) }
            .singleOrNull()?.let { return it.id to it.words.size }
        val word = words[at]
        roster.filter { it.first == word }.let { exact -> if (exact.isNotEmpty()) return exact.singleOrNull()?.let { it.id to 1 } }
        if (!guess || word.length < FUZZY_MIN) return null
        return roster.filter { it.first.length >= FUZZY_MIN && oneOff(word, it.first) }.singleOrNull()?.let { it.id to 1 }
    }

    /** True when [a] and [b] differ by exactly one inserted, deleted or changed letter. */
    internal fun oneOff(a: String, b: String): Boolean {
        if (a == b || kotlin.math.abs(a.length - b.length) > 1) return false
        var i = 0
        var j = 0
        var edits = 0
        while (i < a.length && j < b.length) {
            if (a[i] == b[j]) {
                i++
                j++
                continue
            }
            if (++edits > 1) return false
            when {
                a.length > b.length -> i++
                a.length < b.length -> j++
                else -> {
                    i++
                    j++
                }
            }
        }
        return edits + (a.length - i) + (b.length - j) == 1
    }

    /**
     * The words of [text] and where each sits: lower-case letters and digits (Unicode-aware), with
     * "@" mentions left as words. Marks are dropped, so the dot a lower-cased Turkish "İ" leaves
     * behind goes and "İlqar" matches "ilqar".
     */
    private fun words(text: String): List<Word> = WORD.findAll(text).mapNotNull { match ->
        val key = Normalizer.normalize(match.value, Normalizer.Form.NFKC).lowercase(Locale.ROOT).replace(NOT_WORD, "")
        if (key.isEmpty()) null else Word(key, match.range.first, match.range.last + 1)
    }.toList()
}
