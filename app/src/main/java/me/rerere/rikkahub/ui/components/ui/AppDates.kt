package me.rerere.rikkahub.ui.components.ui

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeParseException
import me.rerere.rikkahub.utils.toLocalString

/** "3 Mar" (or "Mar 3", by locale) this year, "3 Mar 2025" another year: never "2025-03-03". */
fun humanDay(day: LocalDate, today: LocalDate = LocalDate.now()): String =
    day.toLocalString(includeYear = day.year != today.year)

/** [humanDay] for a moment in time, on the phone's calendar. */
fun humanDay(ms: Long, today: LocalDate = LocalDate.now(), zone: ZoneId = ZoneId.systemDefault()): String =
    humanDay(Instant.ofEpochMilli(ms).atZone(zone).toLocalDate(), today)

/** [humanDay] for a stored "yyyy-MM-dd"; text that is not a date comes back as it was. */
fun humanDay(iso: String, today: LocalDate = LocalDate.now()): String =
    try {
        humanDay(LocalDate.parse(iso), today)
    } catch (_: DateTimeParseException) {
        iso
    }
