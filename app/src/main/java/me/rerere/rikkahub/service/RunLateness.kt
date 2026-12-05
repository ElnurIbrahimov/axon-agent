package me.rerere.rikkahub.service

/**
 * Whole minutes a scheduled run started after its slot, or null when it was on time (under five
 * minutes) or never started (a skip). Shown in run history so a late brief is visible, not guessed.
 */
internal fun runLateMinutes(scheduledAtMs: Long, startedAtMs: Long, outcome: String): Long? {
    if (outcome.startsWith("skipped") || outcome == "concurrent_skip") return null
    return ((startedAtMs - scheduledAtMs) / 60_000L).takeIf { it >= 5 }
}

/** "12m" or "2h 5m". */
internal fun formatLateness(minutes: Long): String =
    if (minutes < 60) "${minutes}m" else "${minutes / 60}h ${minutes % 60}m"
