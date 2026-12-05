package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale
import kotlinx.coroutines.delay
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.modifier.softShadow
import me.rerere.rikkahub.ui.theme.appSurfaces

/**
 * Pure date-grouping policy for the transcript.
 *
 * Dates are shown on the first displayed group and whenever the adjacent displayed date
 * changes. A/B/A therefore repeats A at each transition; no global dedup and no sorting.
 * A separator is rendered INSIDE the existing keyed group item, so lazy-list indices never
 * shift (deep links, favorites and the message jumper keep their index math).
 */
internal fun dateSeparatorDates(dates: List<LocalDate>): List<LocalDate?> {
    if (dates.isEmpty()) return emptyList()
    return dates.mapIndexed { index, date ->
        if (index == 0 || dates[index - 1] != date) date else null
    }
}

internal fun chatDateLabel(
    date: LocalDate,
    today: LocalDate,
    locale: Locale,
    todayLabel: String,
    yesterdayLabel: String,
): String = when (date) {
    today -> todayLabel
    today.minusDays(1) -> yesterdayLabel
    else -> DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)
        .withLocale(locale)
        .format(date)
}

/** Milliseconds until the next local midnight; never negative, at least 1ms. */
internal fun nextChatDateRefreshDelayMillis(now: Instant, zone: ZoneId): Long {
    val today = now.atZone(zone).toLocalDate()
    val nextMidnight = today.plusDays(1).atStartOfDay(zone).toInstant()
    return (nextMidnight.toEpochMilli() - now.toEpochMilli()).coerceAtLeast(1L)
}

/**
 * Today's local date, refreshed at the next local midnight. This is presentation-only: it
 * never reorders messages or touches stored timestamps.
 */
@Composable
internal fun rememberChatToday(): LocalDate {
    var today by remember { mutableStateOf(LocalDate.now()) }
    LaunchedEffect(Unit) {
        while (true) {
            val zone = ZoneId.systemDefault()
            today = LocalDate.now(zone)
            delay(nextChatDateRefreshDelayMillis(Instant.now(), zone))
        }
    }
    return today
}

/**
 * One non-interactive separator row: localized label between two divider arms. The full
 * absolute date is exposed to accessibility even when the visible label is Today/Yesterday.
 */
@Composable
internal fun ChatDateSeparator(
    date: LocalDate,
    today: LocalDate,
    modifier: Modifier = Modifier,
) {
    val locale = LocalConfiguration.current.locales[0]
    val label = chatDateLabel(
        date = date,
        today = today,
        locale = locale,
        todayLabel = stringResource(R.string.chat_page_today),
        yesterdayLabel = stringResource(R.string.chat_page_yesterday),
    )
    val absolute = date.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale))
    val accessibilityLabel = if (label == absolute) absolute else "$label, $absolute"
    // The day alone, small and centred: rules across the whole column read as page breaks.
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp)
            .semantics { contentDescription = accessibilityLabel },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        ChatDayPill(text = label)
    }
}

/** "Daily brief · Wednesday, November 25": the brief's [title] and its day, written for [locale]. */
internal fun dailyBriefDividerLabel(title: String, day: LocalDate, locale: Locale): String {
    val pattern = when (locale.language) {
        "zh", "ja" -> "M月d日 EEEE"
        "ko" -> "M월 d일 EEEE"
        "en" -> "EEEE, MMMM d"
        else -> "EEEE, d MMMM"
    }
    return "$title · " + DateTimeFormatter.ofPattern(pattern, locale).format(day)
}

/**
 * Where each Daily brief starts in its one shared chat, in place of its hidden request turn: the
 * date pill's quiet style, the day taken from the turn's own timestamp.
 */
@Composable
internal fun DailyBriefDivider(
    day: LocalDate,
    modifier: Modifier = Modifier,
) {
    val label = dailyBriefDividerLabel(
        title = stringResource(R.string.chat_page_daily_brief),
        day = day,
        locale = LocalConfiguration.current.locales[0],
    )
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        ChatDayPill(text = label)
    }
}

@Composable
private fun ChatDayPill(
    text: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier
            .clip(CircleShape)
            .background(MaterialTheme.appSurfaces.raised.copy(alpha = 0.7f))
            .padding(horizontal = 12.dp, vertical = 4.dp),
    )
}
