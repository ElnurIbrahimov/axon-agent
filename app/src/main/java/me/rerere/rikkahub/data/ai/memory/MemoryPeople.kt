package me.rerere.rikkahub.data.ai.memory

/**
 * M4 - same-name people. "Kamran" the colleague and "Kamran" the cousin share one entity, so recall
 * hopped from a work question to the cousin's visit. A name whose memories give it two different
 * relationships is flagged; the owner says "same person" or splits it. Only the owner's split
 * creates a second entity (no unique-key change: the second one is keyed "kamran#2").
 */

/** Relationship words by kind (English, Azerbaijani, Russian stems). Two kinds on one name: maybe two people. */
private val ROLE_WORDS: Map<String, Regex> = linkedMapOf(
    "colleague" to Regex("\\b(colleague|co-?worker|boss|manager|teammate)|h\u0259mkar|\u043a\u043e\u043b\u043b\u0435\u0433|\u043d\u0430\u0447\u0430\u043b\u044c\u043d\u0438\u043a", RegexOption.IGNORE_CASE),
    "cousin" to Regex("\\bcousin|\u0259mio\u011flu|day\u0131o\u011flu|xalao\u011flu|bibio\u011flu|\u0434\u0432\u043e\u044e\u0440\u043e\u0434\u043d", RegexOption.IGNORE_CASE),
    "sibling" to Regex("\\b(brother|sister)\\b|qarda\u015f|bac\u0131|\u0431\u0440\u0430\u0442|\u0441\u0435\u0441\u0442\u0440", RegexOption.IGNORE_CASE),
    "parent" to Regex("\\b(father|mother|dad|mom|mum)\\b|\u043e\u0442\u0435\u0446|\u043c\u0430\u0442\u044c|\u043c\u0430\u043c\u0430|\u043f\u0430\u043f\u0430", RegexOption.IGNORE_CASE),
    "child" to Regex("\\b(son|daughter)\\b|\u0441\u044b\u043d|\u0434\u043e\u0447", RegexOption.IGNORE_CASE),
    "partner" to Regex("\\b(wife|husband|girlfriend|boyfriend|fianc\u00e9e?)\\b|h\u0259yat yolda\u015f|\u0436\u0435\u043d\u0430|\u043c\u0443\u0436", RegexOption.IGNORE_CASE),
    "friend" to Regex("\\bfriend|\\bdost\\b|\u0434\u0440\u0443\u0433|\u043f\u043e\u0434\u0440\u0443\u0433", RegexOption.IGNORE_CASE),
    "neighbour" to Regex("\\bneighbou?r|qon\u015fu|\u0441\u043e\u0441\u0435\u0434", RegexOption.IGNORE_CASE),
    "client" to Regex("\\b(client|customer)\\b|m\u00fc\u015ft\u0259ri|\u043a\u043b\u0438\u0435\u043d\u0442", RegexOption.IGNORE_CASE),
    "doctor" to Regex("\\b(doctor|dentist|therapist)\\b|h\u0259kim|\u0432\u0440\u0430\u0447", RegexOption.IGNORE_CASE),
)

/** The relationship kinds the memories of one name give it. */
internal fun entityRoles(texts: List<String>): Set<String> =
    ROLE_WORDS.filterValues { regex -> texts.any { regex.containsMatchIn(it) } }.keys

/** Entity types: the owner said these memories are one person (with or without a nightly summary). */
internal const val ONE_PERSON_TYPE = "one_person"
internal const val ONE_PERSON_NO_INSIGHT_TYPE = "one_person_no_insight"

internal fun entityConfirmedOne(type: String): Boolean = type == ONE_PERSON_TYPE || type == ONE_PERSON_NO_INSIGHT_TYPE

internal fun entityNoInsight(type: String): Boolean = type == NO_INSIGHT_ENTITY_TYPE || type == ONE_PERSON_NO_INSIGHT_TYPE

/** [type] with the nightly summary switched off, keeping the owner's "one person". */
internal fun withNoInsight(type: String): String = if (entityConfirmedOne(type)) ONE_PERSON_NO_INSIGHT_TYPE else NO_INSIGHT_ENTITY_TYPE

/** [type] marked "one person", keeping a switched-off summary. */
internal fun asOnePerson(type: String): String = if (entityNoInsight(type)) ONE_PERSON_NO_INSIGHT_TYPE else ONE_PERSON_TYPE

/** Two or more relationships and no "same person" from the owner: recall and summaries leave it alone. */
internal fun entityAmbiguous(type: String, texts: List<String>): Boolean =
    !entityConfirmedOne(type) && entityRoles(texts).size >= 2

/** The key and display name of the next split-off entity: "kamran#2" / "Kamran (2)", the first free number. */
internal fun splitName(normalized: String, name: String, taken: Set<String>): Pair<String, String> {
    val base = normalized.substringBefore('#')
    val baseName = name.replace(Regex("\\s*\\(\\d+\\)$"), "")
    var n = 2
    while ("$base#$n" in taken) n++
    return "$base#$n" to "$baseName ($n)"
}
