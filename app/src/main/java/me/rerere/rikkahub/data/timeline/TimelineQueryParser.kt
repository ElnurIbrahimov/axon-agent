package me.rerere.rikkahub.data.timeline

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.temporal.TemporalAdjusters
import java.util.Locale

/** Half-open window [startMs, endMsExclusive) produced by a natural-language query. */
data class TimeRange(val startMs: Long, val endMsExclusive: Long) {
    operator fun contains(ms: Long): Boolean = ms in startMs until endMsExclusive

    /** Human label: single day, whole month, or a ranged short-date pair. */
    fun label(): String {
        val zone = ZoneId.systemDefault()
        val start = Instant.ofEpochMilli(startMs).atZone(zone)
        val end = Instant.ofEpochMilli(endMsExclusive - 1).atZone(zone)
        return when {
            start.toLocalDate() == end.toLocalDate() ->
                start.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM))
            start.dayOfMonth == 1 &&
                end.toLocalDate() == start.toLocalDate().plusMonths(1).minusDays(1) ->
                start.format(DateTimeFormatter.ofPattern("MMMM yyyy", Locale.getDefault()))
            else -> "%s \u2013 %s".format(
                start.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.SHORT)),
                end.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.SHORT)),
            )
        }
    }
}

private val MONTHS = listOf(
    "january", "february", "march", "april", "may", "june",
    "july", "august", "september", "october", "november", "december",
)
private val MONTH_ABBREVS = listOf(
    "jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec",
)
private val RANGE_WORDS = setOf("today", "yesterday", "this", "last", "week", "month", "in") +
    MONTHS + MONTH_ABBREVS

/**
 * SOTA plan 1.3 - parses natural time phrases out of a timeline query. Pure: the caller
 * injects `now` and the zone so the truth table is deterministic in tests.
 *
 * Recognised: today, yesterday, this week, last week (previous calendar week),
 * this month, last month, a month name (optionally with a 4-digit year).
 */
fun parseTimelineRange(
    query: String,
    nowMs: Long = System.currentTimeMillis(),
    zone: ZoneId = ZoneId.systemDefault(),
): TimeRange? {
    val q = query.lowercase(Locale.ROOT)
    if (q.isBlank()) return null
    val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()

    fun rangeOf(start: LocalDate, endExclusive: LocalDate): TimeRange = TimeRange(
        start.atStartOfDay(zone).toInstant().toEpochMilli(),
        endExclusive.atStartOfDay(zone).toInstant().toEpochMilli(),
    )

    if (Regex("\\btoday\\b").containsMatchIn(q)) return rangeOf(today, today.plusDays(1))
    if (Regex("\\byesterday\\b").containsMatchIn(q)) return rangeOf(today.minusDays(1), today)
    if (Regex("\\blast week\\b").containsMatchIn(q)) {
        val monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).minusWeeks(1)
        return rangeOf(monday, monday.plusWeeks(1))
    }
    if (Regex("\\bthis week\\b").containsMatchIn(q)) {
        val monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        return rangeOf(monday, monday.plusWeeks(1))
    }
    if (Regex("\\bthis month\\b").containsMatchIn(q)) {
        val first = today.withDayOfMonth(1)
        return rangeOf(first, first.plusMonths(1))
    }
    if (Regex("\\blast month\\b").containsMatchIn(q)) {
        val first = today.withDayOfMonth(1).minusMonths(1)
        return rangeOf(first, first.plusMonths(1))
    }
    MONTHS.forEachIndexed { index, name ->
        val matches = Regex("\\b$name\\b").containsMatchIn(q) ||
            Regex("\\b${MONTH_ABBREVS.getOrNull(index) ?: name}\\b").containsMatchIn(q)
        if (matches) {
            val year = Regex("\\b(20\\d{2})\\b").find(q)?.value?.toInt() ?: today.year
            val first = LocalDate.of(year, index + 1, 1)
            return rangeOf(first, first.plusMonths(1))
        }
    }
    return null
}

/** The query text with the recognised range tokens removed - the free-text part. */
fun queryRemainder(query: String): String = query
    .split(Regex("\\s+"))
    .filter { token ->
        val t = token.lowercase(Locale.ROOT)
        t.isNotBlank() && t !in RANGE_WORDS && !Regex("20\\d{2}").matches(t)
    }
    .joinToString(" ")

/** True when [event] falls inside [range] (when given) and matches the free text. */
fun matchesTimelineQuery(event: TimelineEvent, query: String, range: TimeRange?): Boolean {
    if (range != null && event.timestampMs !in range) return false
    val rest = queryRemainder(query)
    if (rest.isBlank()) return true
    val haystack = "${event.title} ${event.snippet}".lowercase(Locale.ROOT)
    return rest.split(Regex("\\s+")).all { token -> haystack.contains(token.lowercase(Locale.ROOT)) }
}
