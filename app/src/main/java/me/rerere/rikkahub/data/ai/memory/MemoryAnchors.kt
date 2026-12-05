package me.rerere.rikkahub.data.ai.memory

/**
 * What two memories must agree on before they may become one: the days, numbers and names they
 * state, and whether they deny something. The word-overlap guards drop tokens shorter than three
 * characters, so "Dentist appointment March 3" and "... March 5" looked identical and the new day
 * was dropped as a duplicate. English, Russian and Azerbaijani.
 *
 * - [dates]: "M-D" ("3-3" for "March 3", "3 марта", "3 mart", "2026-03-03", "03.03"). A year
 *   written with the date stays among [numbers], so 2026 and 2027 still differ.
 * - [numbers]: every other digit run, leading zeros dropped, a decimal comma read as a point
 *   ("v0.78" gives "0.78", "03" gives "3").
 * - [names]: capitalised words that do not start a sentence, plus the known entity names the
 *   text mentions, folded with [foldForMatch].
 * - [negated]: the text holds a negation (not, never, n't, не, нет, никогда, deyil, yox, heç...).
 */
data class MemoryAnchors(
    val dates: Set<String>,
    val numbers: Set<String>,
    val names: Set<String>,
    val negated: Boolean,
)

/**
 * Two memories state different facts: both name a date, a number or a name and the sets differ, or
 * exactly one of them is negated. An extension (one side has a date, the other none) is not a
 * conflict.
 */
fun anchorsConflict(a: MemoryAnchors, b: MemoryAnchors): Boolean =
    a.negated != b.negated ||
        bothSetAndDifferent(a.dates, b.dates) ||
        bothSetAndDifferent(a.numbers, b.numbers) ||
        bothSetAndDifferent(a.names, b.names)

/**
 * [kept] holds every date, number and name of [dropped], with the same negation: keeping [kept] in
 * place of [dropped] loses none of them. A merge that keeps one text and drops the other needs it,
 * because an extension is not a conflict ("gym" / "gym at 7") but dropping the "7" still loses it.
 */
fun anchorsCover(kept: MemoryAnchors, dropped: MemoryAnchors): Boolean =
    kept.negated == dropped.negated &&
        kept.dates.containsAll(dropped.dates) &&
        kept.numbers.containsAll(dropped.numbers) &&
        kept.names.containsAll(dropped.names)

private fun bothSetAndDifferent(a: Set<String>, b: Set<String>): Boolean =
    a.isNotEmpty() && b.isNotEmpty() && a != b

/** The anchors of [text]; [knownNames] are entity names (people, places, things) known to the pool. */
fun memoryAnchorsOf(text: String, knownNames: Collection<String> = emptyList()): MemoryAnchors {
    val folded = foldForMatch(text)
    // Digits a date used up are blanked before the number pass, so "March 3" is a date, not also a "3".
    val rest = folded.toCharArray()
    val dates = LinkedHashSet<String>()
    val numbers = LinkedHashSet<String>()
    fun blank(range: IntRange) {
        for (i in range) rest[i] = ' '
    }
    fun addDate(month: Int, day: Int): Boolean {
        if (month !in 1..12 || day !in 1..31) return false
        dates += "$month-$day"
        return true
    }
    ISO_DATE.findAll(folded).forEach { match ->
        val (year, month, day) = match.destructured
        if (addDate(month.toInt(), day.toInt())) {
            numbers += normalizeNumber(year)
            blank(match.range)
        }
    }
    NUMERIC_DATE.findAll(folded).forEach { match ->
        if (match.range.any { rest[it] == ' ' }) return@forEach
        val day = match.groupValues[1]
        val separator = match.groupValues[2]
        val month = match.groupValues[3]
        val year = match.groupValues[4]
        // "1.5" is a decimal: without a year the month must be written with two digits.
        if (year.isEmpty() && month.length < 2) return@forEach
        if (!addDate(month.toInt(), day.toInt())) return@forEach
        when {
            year.isNotEmpty() -> {
                numbers += if (year.length == 2) fullYear(year.toInt()) else normalizeNumber(year)
                blank(match.range)
            }
            // "12.05" may also be a decimal (12.05 kg): it stays a number too, so "12.50" still differs.
            separator == "." -> Unit
            else -> blank(match.range)
        }
    }
    // "March 3", "Mar. 3rd", "martın 3-ü": the month word first.
    MONTH_DAY.findAll(folded).forEach { match ->
        val dayGroup = match.groups[2] ?: return@forEach
        if (rest[dayGroup.range.first] == ' ') return@forEach
        val month = monthOf(match.groupValues[1]) ?: return@forEach
        if (addDate(month, dayGroup.value.toInt())) blank(dayGroup.range)
    }
    // "3 марта", "3 mart", "3rd of March", "3-го марта": the day first.
    DAY_MONTH.findAll(folded).forEach { match ->
        val dayGroup = match.groups[1] ?: return@forEach
        if (rest[dayGroup.range.first] == ' ') return@forEach
        // "Option 3 may fail": English "may" before a verb is not a month ("3 may" alone, in
        // Azerbaijani or English, still is).
        if (match.groupValues[2] == "may" && MODAL_MAY_NEXT.containsMatchIn(folded.substring(match.range.last + 1))) {
            return@forEach
        }
        val month = monthOf(match.groupValues[2]) ?: return@forEach
        if (addDate(month, dayGroup.value.toInt())) blank(dayGroup.range)
    }
    NUMBER.findAll(String(rest)).forEach { numbers += normalizeNumber(it.value) }
    return MemoryAnchors(
        dates = dates,
        numbers = numbers,
        names = namesOf(text, folded, knownNames),
        negated = NEGATION.containsMatchIn(folded),
    )
}

/** yyyy-mm-dd. */
private val ISO_DATE = Regex("""(?<![0-9])([0-9]{4})-([0-9]{1,2})-([0-9]{1,2})(?![0-9])""")

/** dd.mm or dd/mm, with an optional year; never inside a longer dotted run ("v1.2.3", "0.78.1"). */
private val NUMERIC_DATE =
    Regex("""(?<![\p{L}0-9.,/])([0-9]{1,2})([./])([0-9]{1,2})(?:[./]([0-9]{4}|[0-9]{2}))?(?![0-9]|[.,/][0-9])""")

/** A word, then a day: "march 3", "mar. 3rd", "martin 3" (folded "martın 3-ü"). */
private val MONTH_DAY =
    Regex("""(?<![\p{L}])([\p{L}]+)\.?\s+([0-9]{1,2})(?:st|nd|rd|th)?(?![\p{L}0-9]|[.,:][0-9])""")

/** A day, then a word: "3 марта", "3 martda", "3rd of march", "3-го марта", "3-cu mart". */
private val DAY_MONTH =
    Regex("""(?<![\p{L}0-9.,:/])([0-9]{1,2})(?:st|nd|rd|th|-[\p{L}]{1,3})?\s+(?:of\s+)?([\p{L}]+)""")

/** What follows the modal verb "may" ("may fail", "may not", "may be"), at the start of the rest. */
private val MODAL_MAY_NEXT = Regex(
    """^\s+(?:be|not|have|fail|need|take|come|go|want|help|work|change|break|happen|also|still|well|get|become|cause|lead|seem|look|make|use|run|stop|start|lose|win|end)(?![\p{L}])""",
)

/** A digit run with its decimal or version parts: "7", "0.78", "1,5". */
private val NUMBER = Regex("""(?<![0-9])[0-9]+(?:[.,][0-9]+)*""")

/** On folded text: "heç" reads "hec". "no" covers "no longer". */
private val NEGATION = Regex(
    """(?<![\p{L}0-9])(?:not|no|never|cannot|nobody|nothing|none|не|нет|никогда|deyil[\p{L}]*|yox[\p{L}]*|hec)(?![\p{L}0-9])""" +
        """|[\p{L}]n['’]t(?![\p{L}])""",
)

private val WORD = Regex("""[\p{L}\p{M}]+""")
private val NON_WORD = Regex("""[^\p{L}\p{M}0-9]+""")

private val EN_MONTHS = listOf(
    "january", "february", "march", "april", "may", "june",
    "july", "august", "september", "october", "november", "december",
)
private val EN_MONTH_SHORT = mapOf(
    "jan" to 1, "feb" to 2, "mar" to 3, "apr" to 4, "jun" to 6, "jul" to 7, "aug" to 8,
    "sep" to 9, "sept" to 9, "oct" to 10, "nov" to 11, "dec" to 12,
)
private val AZ_MONTH_NAMES = listOf(
    "yanvar", "fevral", "mart", "aprel", "may", "iyun",
    "iyul", "avqust", "sentyabr", "oktyabr", "noyabr", "dekabr",
)

/** Case endings after an Azerbaijani month, folded: martda, martdan, martın, marta, martı... */
private val AZ_MONTH_ENDINGS = setOf("", "da", "de", "dan", "den", "in", "un", "a", "e", "i", "u", "ta", "te", "tan", "ten")

/** Folded Russian month stems ("марта", "марте"); May is listed whole, "май" folds to "маи". */
private val RU_MONTH_STEMS = listOf(
    "январ" to 1, "феврал" to 2, "март" to 3, "апрел" to 4, "июн" to 6, "июл" to 7,
    "август" to 8, "сентябр" to 9, "октябр" to 10, "ноябр" to 11, "декабр" to 12,
)
private val RU_MAY = setOf("маи", "мая", "мае", "маю", "маем")

/** The month a folded word names, in English, Azerbaijani or Russian; null for any other word. */
private fun monthOf(word: String): Int? {
    EN_MONTHS.indexOf(word).takeIf { it >= 0 }?.let { return it + 1 }
    EN_MONTH_SHORT[word]?.let { return it }
    AZ_MONTH_NAMES.forEachIndexed { index, name ->
        if (word.startsWith(name) && word.substring(name.length) in AZ_MONTH_ENDINGS) return index + 1
    }
    if (word in RU_MAY) return 5
    return RU_MONTH_STEMS.firstOrNull { word.startsWith(it.first) }?.second
}

/** "26" in "03.03.26" is 2026; "95" is 1995. */
private fun fullYear(twoDigits: Int): String = (if (twoDigits <= 69) 2000 + twoDigits else 1900 + twoDigits).toString()

private fun normalizeNumber(raw: String): String {
    val parts = raw.replace(',', '.').split('.')
    val head = parts.first().trimStart('0').ifEmpty { "0" }
    return (listOf(head) + parts.drop(1)).joinToString(".")
}

/**
 * Capitalised words that do not open a sentence, plus the [knownNames] that [folded] mentions. An
 * English month is a date, not a name: "March 3" and "2026-03-03" must not differ by a name.
 */
private fun namesOf(text: String, folded: String, knownNames: Collection<String>): Set<String> {
    val names = LinkedHashSet<String>()
    WORD.findAll(text).forEach { match ->
        val word = match.value
        if (word.length >= 2 && word[0].isUpperCase() && !opensSentence(text, match.range.first)) {
            val name = foldForMatch(word)
            if (name !in EN_MONTHS && name !in EN_MONTH_SHORT) names += name
        }
    }
    if (knownNames.isNotEmpty()) {
        val words = folded.split(NON_WORD).filter { it.isNotEmpty() }
        for (name in knownNames) {
            val parts = foldForMatch(name).split(NON_WORD).filter { it.isNotEmpty() }
            if (parts.isEmpty() || parts.sumOf { it.length } < 2) continue
            if (java.util.Collections.indexOfSubList(words, parts) >= 0) names += parts.joinToString(" ")
        }
    }
    return names
}

private const val SENTENCE_ENDS = ".!?…:;\n\r"
private const val OPENERS = "\"'«»“”„‘’()[]-–—•*"

/** The word at [start] opens the text, a sentence or a line (quotes, brackets and bullets skipped). */
private fun opensSentence(text: String, start: Int): Boolean {
    var i = start - 1
    while (i >= 0 && text[i] !in SENTENCE_ENDS && (text[i].isWhitespace() || text[i] in OPENERS)) i--
    return i < 0 || text[i] in SENTENCE_ENDS
}
