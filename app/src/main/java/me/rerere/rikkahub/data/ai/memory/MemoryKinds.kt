package me.rerere.rikkahub.data.ai.memory

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters

/**
 * Phase 4 - the memory types extraction may declare. A type lives in the row's tags as
 * "kind:<type>", so no schema change is needed; recall weighs it against the question.
 */
val MEMORY_KINDS = listOf("fact", "preference", "person", "project", "event", "procedure", "decision", "idea")

/** Memory plan 3.4 - one of his own ideas (a hypothesis, design, architecture, project direction). */
const val IDEA_KIND = "idea"

/** Memory plan 2.2 - a habit learned from what he did (say-do). Written by code only. */
const val BEHAVIOR_KIND = "behavior"

/** Kinds the app writes itself: read back like any kind, never offered to the extractor or the memory tool. */
val INTERNAL_MEMORY_KINDS = setOf(BEHAVIOR_KIND)

internal const val KIND_TAG_PREFIX = "kind:"

/** Phase 4 - the mark the nightly pass puts on faded rows: kept and searchable, never injected. */
internal const val ARCHIVED_TAG = "archived"

/** Rows untouched this long, unpinned and rarely used, fade to the archive. */
internal const val ARCHIVE_AFTER_DAYS = 90L
internal const val ARCHIVE_MAX_USES = 3
private const val DAY_MS = 24L * 60 * 60 * 1000

internal fun tagList(tags: String?): List<String> =
    tags?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()

fun memoryKindOf(tags: String?): String? =
    tagList(tags).firstOrNull { it.startsWith(KIND_TAG_PREFIX) }
        ?.removePrefix(KIND_TAG_PREFIX)
        ?.takeIf { it in MEMORY_KINDS || it in INTERNAL_MEMORY_KINDS }

fun isArchivedMemory(tags: String?): Boolean = ARCHIVED_TAG in tagList(tags)

/** The owner's own tags: [tags] without the marks the app adds (archive, kind, importance, slot, event...). */
fun userTags(tags: String?): List<String> = tagList(tags).filterNot(::isSystemMemoryTag)

/**
 * M2 - what a fact is one value of ("owner.home_city", "sarah.job"). A new value for the same slot
 * marks the older row [STALE_TAG] instead of both being served as true.
 */
internal const val SLOT_TAG_PREFIX = "slot:"

/** M2 - a row a newer one may have replaced: recall says so, and the owner settles it in the check-up. */
internal const val STALE_TAG = "suspect:stale"

/** M3 - the day an event happens or happened ("event:2026-12-03"). */
internal const val EVENT_TAG_PREFIX = "event:"

/** M6 - advice or a plan the assistant suggested and the owner clearly accepted. */
internal const val ASSISTANT_SOURCE_TAG = "source:assistant"

/** M7b - the owner was asked how a past event went (or said not to ask): never asked again. */
internal const val ASKED_TAG = "asked:outcome"

/** M7b - how long after its day a past event is still worth one "how did it go?". */
internal const val FOLLOW_UP_DAYS = 7L

/** Most past events offered at once. */
internal const val MAX_FOLLOW_UPS = 3

/**
 * M7b - past events worth one gentle "how did it go?": an event day in the last [FOLLOW_UP_DAYS]
 * days (not today), never asked about, not archived. Most recent first.
 */
internal fun eventsToFollowUp(rows: List<me.rerere.rikkahub.data.model.AssistantMemory>, today: LocalDate): List<me.rerere.rikkahub.data.model.AssistantMemory> =
    rows.mapNotNull { row ->
        val day = memoryEventDate(row.tags) ?: return@mapNotNull null
        val tags = tagList(row.tags)
        if (ASKED_TAG in tags || ARCHIVED_TAG in tags) return@mapNotNull null
        if (!day.isBefore(today) || day.isBefore(today.minusDays(FOLLOW_UP_DAYS))) return@mapNotNull null
        row to day
    }.sortedByDescending { it.second }.take(MAX_FOLLOW_UPS).map { it.first }

/** Longest slot name kept ("person.what"). */
internal const val MAX_SLOT_CHARS = 40

/** Tags the app sets; they ride on top of the owner's tag cap and never show as the owner's tags. */
internal fun isSystemMemoryTag(tag: String): Boolean =
    tag == ARCHIVED_TAG || tag == STALE_TAG || tag == ASSISTANT_SOURCE_TAG || tag == ASKED_TAG ||
        tag.startsWith(KIND_TAG_PREFIX) || tag.startsWith(IMPORTANCE_TAG_PREFIX) ||
        tag.startsWith(SLOT_TAG_PREFIX) || tag.startsWith(EVENT_TAG_PREFIX)

/** A slot as the extractor wrote it, cleaned ("Owner.Home City" -> "owner.home_city"); null when unusable. */
internal fun normalizeSlot(raw: String?): String? =
    raw?.trim()?.lowercase()
        ?.replace(Regex("[\\s-]+"), "_")
        ?.filter { it.isLetterOrDigit() || it == '.' || it == '_' }
        ?.takeIf { it.length in 3..MAX_SLOT_CHARS && '.' in it && !it.startsWith('.') && !it.endsWith('.') }

internal fun memorySlotOf(tags: String?): String? =
    tagList(tags).firstOrNull { it.startsWith(SLOT_TAG_PREFIX) }?.removePrefix(SLOT_TAG_PREFIX)?.takeIf { it.isNotEmpty() }

internal fun isSuspectStale(tags: String?): Boolean = STALE_TAG in tagList(tags)

internal fun isFromAssistant(tags: String?): Boolean = ASSISTANT_SOURCE_TAG in tagList(tags)

internal fun memoryEventDate(tags: String?): LocalDate? =
    parseIsoDay(tagList(tags).firstOrNull { it.startsWith(EVENT_TAG_PREFIX) }?.removePrefix(EVENT_TAG_PREFIX))

private val ISO_DAY = Regex("""(\d{4})-(\d{2})-(\d{2})""")

/** yyyy-MM-dd as a date; null for anything else, a 31 February included (never throws). */
internal fun parseIsoDay(raw: String?): LocalDate? {
    val match = ISO_DAY.matchEntire(raw?.trim() ?: return null) ?: return null
    val (year, month, day) = match.destructured
    val m = month.toInt()
    if (m !in 1..12) return null
    val yearMonth = java.time.YearMonth.of(year.toInt(), m)
    return if (yearMonth.isValidDay(day.toInt())) yearMonth.atDay(day.toInt()) else null
}

/**
 * How much a memory matters, set at write time and kept as a system tag like the kind:
 * "importance:high" (health, family, deadlines, promises) or "importance:low" (a passing detail);
 * no tag = ordinary. Recall weighs it, and a key fact never fades to the archive.
 */
internal const val IMPORTANCE_TAG_PREFIX = "importance:"
internal const val IMPORTANCE_LOW = 1
internal const val IMPORTANCE_NORMAL = 2
internal const val IMPORTANCE_HIGH = 3

fun memoryImportanceOf(tags: String?): Int =
    when (tagList(tags).firstOrNull { it.startsWith(IMPORTANCE_TAG_PREFIX) }?.removePrefix(IMPORTANCE_TAG_PREFIX)) {
        "high" -> IMPORTANCE_HIGH
        "low" -> IMPORTANCE_LOW
        else -> IMPORTANCE_NORMAL
    }

/** The tag for [level], or null for an ordinary memory. */
internal fun importanceTag(level: Int): String? = when {
    level >= IMPORTANCE_HIGH -> IMPORTANCE_TAG_PREFIX + "high"
    level <= IMPORTANCE_LOW -> IMPORTANCE_TAG_PREFIX + "low"
    else -> null
}

/** Recall weight: a key fact outranks chatter of equal relevance; a passing detail gives way. */
internal fun importanceFactor(tags: String?): Double = when (memoryImportanceOf(tags)) {
    IMPORTANCE_HIGH -> 1.2
    IMPORTANCE_LOW -> 0.85
    else -> 1.0
}

/** Memory kinds the 90-day archive leaves alone: people, preferences, habits and his ideas do not go stale. */
val ARCHIVE_EXEMPT_KINDS = setOf("person", "preference", BEHAVIOR_KIND, IDEA_KIND)

/**
 * Health facts never fade, whatever their kind: an allergy or a medication is rarely mentioned and
 * must still be known the one day it matters. English, Russian and Azerbaijani stems.
 */
private val HEALTH_WORDS = Regex(
    "allerg|anaphyla|medicat|medicine|prescri|insulin|diabet|asthma|epilep|inhaler|blood type|" +
        "pregnan|penicillin|аллерг|лекарств|диабет|астм|эпилеп|инсулин|allergi|dərman|diabet",
    RegexOption.IGNORE_CASE,
)

internal fun mentionsHealth(content: String): Boolean = HEALTH_WORDS.containsMatchIn(content)

/** True when a row should rest in the archive; false brings an archived row back. */
internal fun shouldArchiveMemory(pinned: Boolean, usedCount: Int, lastTouchedMs: Long, nowMs: Long): Boolean =
    !pinned && usedCount < ARCHIVE_MAX_USES && nowMs - lastTouchedMs > ARCHIVE_AFTER_DAYS * DAY_MS

private val PERSON_CUES = Regex(
    """\b(who|whom|whose)\b|\b(my|his|her|their)\s+(wife|husband|mother|mom|father|dad|sister|brother|friend|boss|son|daughter|partner|colleague|kids?)\b""",
)
private val PROCEDURE_CUES = Regex("""\b(how do i|how to|how should i|steps|procedure|routine|workflow)\b""")
private val PREFERENCE_CUES = Regex("""\b(prefer\w*|favou?rite|hate|dislike|rather|do i like|i like)\b""")
private val DECISION_CUES = Regex("""\b(decide[ds]?|decision|chose|choose|picked|plan to|going to)\b""")
private val EVENT_CUES = Regex("""\b(when|what date|what day|appointment|meeting|deadline|birthday|anniversary|trip)\b""")
private val PROJECT_CUES = Regex("""\b(project|working on|building|repo)\b""")

/**
 * Phase 4 - the memory types a question is most likely after. A row of a matching type gets a
 * small recall boost; no cue means no change. English cue words: cheap and predictable.
 */
fun queryIntentKinds(query: String): Set<String> {
    val q = query.lowercase()
    return buildSet {
        if (PERSON_CUES.containsMatchIn(q)) add("person")
        if (PROCEDURE_CUES.containsMatchIn(q)) add("procedure")
        if (PREFERENCE_CUES.containsMatchIn(q)) add("preference")
        if (DECISION_CUES.containsMatchIn(q)) add("decision")
        if (EVENT_CUES.containsMatchIn(q)) add("event")
        if (PROJECT_CUES.containsMatchIn(q)) add("project")
    }
}

private val MONTHS = listOf(
    "january", "february", "march", "april", "may", "june",
    "july", "august", "september", "october", "november", "december",
)
private val MONTH_PHRASE = Regex("""\b(in|during|since|as of|back in|from)\s+(${MONTHS.joinToString("|")})\b""")
private val DAYS_AGO = Regex("""\b(\d{1,2})\s+days?\s+ago\b""")

/*
 * Azerbaijani and Russian time words, matched on folded text ([foldForMatch]): "dünən" reads
 * "dunen", "keçən həftə" reads "kecen hefte", "на этой неделе" reads "на этои неделе". Java's
 * \b only knows ASCII letters on the JVM, so these use letter lookarounds instead.
 */
private val AZ_RU_DAYS_AGO = Regex("""(\d{1,2})\s+(?:gun|день|дн[\p{L}]*)\s+(?:evvel|qabaq|назад)""")
private val AZ_RU_YESTERDAY = Regex("""(?<![\p{L}\p{N}])(?:dunen|вчера)""")
private val AZ_RU_TODAY = Regex("""(?<![\p{L}\p{N}])(?:bu gun|bugun|bu seher|bu axsam|bu gece|сегодня)""")
private val AZ_RU_LAST_WEEK = Regex("""(?<![\p{L}\p{N}])(?:(?:kecen|oten) hefte|прошл[\p{L}]*\s+недел)""")
private val AZ_RU_THIS_WEEK = Regex("""(?<![\p{L}\p{N}])(?:bu hefte|эт[\p{L}]*\s+недел)""")
private val AZ_RU_LAST_MONTH = Regex("""(?<![\p{L}\p{N}])(?:(?:kecen|oten) ay(?:in|da)?(?![\p{L}\p{N}])|прошл[\p{L}]*\s+месяц)""")
private val AZ_RU_THIS_MONTH = Regex("""(?<![\p{L}\p{N}])(?:bu ay(?:in|da)?(?![\p{L}\p{N}])|эт[\p{L}]*\s+месяц)""")
private val AZ_MONTHS = listOf(
    "yanvar", "fevral", "mart", "aprel", "may", "iyun",
    "iyul", "avqust", "sentyabr", "oktyabr", "noyabr", "dekabr",
)

/** "martda" (in March), "mart ayında" (in March), "martdan" (since March). */
private val AZ_MONTH_PHRASE = Regex("""(?<![\p{L}\p{N}])(${AZ_MONTHS.joinToString("|")})(?:\s+ayin)?(da|de|dan|den)(?![\p{L}\p{N}])""")
private val RU_MONTH_STEMS = listOf(
    "январ" to 1, "феврал" to 2, "март" to 3, "апрел" to 4, "мая" to 5, "мае" to 5,
    "июн" to 6, "июл" to 7, "август" to 8, "сентябр" to 9, "октябр" to 10, "ноябр" to 11, "декабр" to 12,
)

private val RU_MONTH_ALTERNATION = RU_MONTH_STEMS.joinToString("|") { it.first }

/** "в марте" (in March), "с марта" (since March). */
private val RU_MONTH_PHRASE = Regex("""(?<![\p{L}\p{N}])(в|во|с|со)\s+($RU_MONTH_ALTERNATION)""")

/**
 * Phase 4 - the time a question names ("yesterday", "last week", "in March", "3 days ago"),
 * as epoch-ms [start, end). Null when it names none. A month without a year means the most
 * recent one; "since March" runs to today. Azerbaijani and Russian phrasings count too.
 */
fun queryTimeWindow(query: String, today: LocalDate, zone: ZoneId): LongRange? {
    val q = foldForMatch(query)
    fun startOf(day: LocalDate) = day.atStartOfDay(zone).toInstant().toEpochMilli()
    fun window(from: LocalDate, toExclusive: LocalDate) = startOf(from) until startOf(toExclusive)
    fun monthWindow(month: Int, since: Boolean): LongRange {
        val year = if (month <= today.monthValue) today.year else today.year - 1
        val first = LocalDate.of(year, month, 1)
        return if (since) window(first, today.plusDays(1)) else window(first, first.plusMonths(1))
    }
    val monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
    (DAYS_AGO.find(q) ?: AZ_RU_DAYS_AGO.find(q))?.let { match ->
        val day = today.minusDays(match.groupValues[1].toLong())
        return window(day, day.plusDays(1))
    }
    return when {
        Regex("""\byesterday\b""").containsMatchIn(q) || AZ_RU_YESTERDAY.containsMatchIn(q) -> window(today.minusDays(1), today)
        Regex("""\b(today|this morning|tonight)\b""").containsMatchIn(q) || AZ_RU_TODAY.containsMatchIn(q) -> window(today, today.plusDays(1))
        Regex("""\blast week\b""").containsMatchIn(q) || AZ_RU_LAST_WEEK.containsMatchIn(q) -> window(monday.minusWeeks(1), monday)
        Regex("""\bthis week\b""").containsMatchIn(q) || AZ_RU_THIS_WEEK.containsMatchIn(q) -> window(monday, today.plusDays(1))
        Regex("""\blast month\b""").containsMatchIn(q) || AZ_RU_LAST_MONTH.containsMatchIn(q) -> today.withDayOfMonth(1).minusMonths(1).let { window(it, it.plusMonths(1)) }
        Regex("""\bthis month\b""").containsMatchIn(q) || AZ_RU_THIS_MONTH.containsMatchIn(q) -> window(today.withDayOfMonth(1), today.plusDays(1))
        else -> MONTH_PHRASE.find(q)?.let { match ->
            monthWindow(MONTHS.indexOf(match.groupValues[2]) + 1, since = match.groupValues[1] == "since")
        } ?: AZ_MONTH_PHRASE.find(q)?.let { match ->
            monthWindow(AZ_MONTHS.indexOf(match.groupValues[1]) + 1, since = match.groupValues[2].endsWith("n"))
        } ?: RU_MONTH_PHRASE.find(q)?.let { match ->
            monthWindow(RU_MONTH_STEMS.first { it.first == match.groupValues[2] }.second, since = match.groupValues[1].startsWith("с"))
        }
    }
}

/** Combining Diacritical Marks (U+0300-U+036F) only: accents go, kana voicing and Hangul stay intact. */
private val COMBINING_ACCENTS = Regex("[\\u0300-\\u036F]")

/**
 * Text folded for matching, never for display: lowercased, Latin and Cyrillic accents dropped
 * (ş to s, ö to o, й to и, ё to е), and the Azerbaijani ı and ə read as i and e. "İlqar" used to
 * lowercase to "i" plus a combining dot that split the word in two, and a typed "ilqar", "Baki"
 * or "Sebnem" never met a stored "İlqar", "Bakı" or "Şəbnəm". Every side of a match folds alike.
 */
internal fun foldForMatch(text: String): String {
    if (text.all { it.code < 0x80 }) return text.lowercase()
    val stripped = COMBINING_ACCENTS.replace(java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFKD), "")
    return java.text.Normalizer.normalize(stripped, java.text.Normalizer.Form.NFC)
        .lowercase()
        .replace('ı', 'i')
        .replace('ə', 'e')
}
