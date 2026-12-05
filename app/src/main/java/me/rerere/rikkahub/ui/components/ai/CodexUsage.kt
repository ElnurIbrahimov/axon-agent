package me.rerere.rikkahub.ui.components.ai

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.codex.CodexAccount
import me.rerere.rikkahub.data.codex.CodexTokenStatus
import me.rerere.rikkahub.data.codex.CodexUsageSnapshot
import me.rerere.rikkahub.data.codex.CodexUsageWindow
import kotlin.math.roundToInt

/**
 * Codex plan-quota helpers shared by the model-list provider header (the slot where
 * OpenAI-compatible providers show a money balance) and the chat header chip. The account
 * repository keeps these snapshots fresh from response rate-limit headers, so the display is
 * passive - no extra network calls; the sheet's refresh button is the only explicit fetch.
 */

/** Remaining percent of a quota window, clamped: the backend can over/under-report. */
internal fun codexRemainingPercent(window: CodexUsageWindow): Int =
    (100.0 - window.usedPercent).roundToInt().coerceIn(0, 100)

/**
 * Picks the snapshot to display: a healthy (enabled, non-INVALID) account with data wins, then
 * any enabled account with data, then any account with data - so the number never disappears
 * just because the account was toggled off or needs re-auth. Null when nothing is known yet.
 */
internal fun codexUsageSnapshot(accounts: List<CodexAccount>): CodexUsageSnapshot? =
    accounts.firstOrNull { it.enabled && it.tokenStatus != CodexTokenStatus.INVALID && it.usage != null }?.usage
        ?: accounts.firstOrNull { it.enabled && it.usage != null }?.usage
        ?: accounts.firstOrNull { it.usage != null }?.usage

/** Compact "5h 62% · wk 91%" line (remaining percent). Null when nothing is known yet. */
internal fun codexUsageCompactText(
    usage: CodexUsageSnapshot?,
    label: (Long?) -> String,
): String? {
    if (usage == null) return null
    val parts = listOfNotNull(usage.primary, usage.secondary).map { window ->
        val name = label(window.windowMinutes)
        val percent = "${codexRemainingPercent(window)}%"
        if (name.isEmpty()) percent else "$name $percent"
    }
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
}

/**
 * The PRIMARY ("5h X%") segment alone, built from the same
 * parts as [codexUsageCompactText]: the narrow-header path used to split the rendered
 * string on " · ", which silently breaks if the separator ever changes.
 */
internal fun codexUsagePrimaryText(
    usage: CodexUsageSnapshot?,
    label: (Long?) -> String,
): String? {
    if (usage == null) return null
    val window = usage.primary ?: return null
    val name = label(window.windowMinutes)
    val percent = "${codexRemainingPercent(window)}%"
    return if (name.isEmpty()) percent else "$name $percent"
}

/** Short window labels (5h / wk / mo) matching the Codex plan windows. */
@Composable
internal fun codexWindowShortLabels(): (Long?) -> String {
    val fiveHour = stringResource(R.string.codex_window_short_five_hour)
    val weekly = stringResource(R.string.codex_window_short_weekly)
    val monthly = stringResource(R.string.codex_window_short_monthly)
    val minutesFormat = stringResource(R.string.codex_window_short_minutes)
    return { minutes ->
        when (minutes) {
            300L -> fiveHour
            10_080L -> weekly
            43_200L -> monthly
            null -> ""
            else -> minutesFormat.format(minutes)
        }
    }
}
