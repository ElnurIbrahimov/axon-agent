package me.rerere.rikkahub.ui.pages.chat

/**
 * SOTA round C - context meter: pure state for the chat top-bar meter and its details.
 *
 * The meter answers "how full is the context window right now?" from the last assistant
 * message's measured prompt tokens against the model's resolved context window
 * (models.dev metadata / per-provider resolution; see Settings.resolveContextLength).
 */
enum class ContextUsageLevel { OK, WARN, DANGER }

data class ContextUsageState(
    val usedTokens: Int,
    val windowTokens: Int?,
    val ratio: Float,
    val percent: Int,
    val level: ContextUsageLevel,
)

object ContextUsage {
    const val DEFAULT_WARN_PERCENT = 60
    const val DEFAULT_DANGER_PERCENT = 85

    /**
     * Null when there is no measured input yet (no assistant turn with usage).
     * A null/zero [windowTokens] (unknown model metadata) yields a tokens-only state
     * (percent 0, level OK) - the UI then shows just the token count.
     */
    fun compute(
        promptTokens: Int?,
        windowTokens: Int?,
        warnPercent: Int = DEFAULT_WARN_PERCENT,
        dangerPercent: Int = DEFAULT_DANGER_PERCENT,
    ): ContextUsageState? {
        val used = promptTokens ?: return null
        if (used <= 0) return null
        if (windowTokens == null || windowTokens <= 0) {
            return ContextUsageState(
                usedTokens = used,
                windowTokens = null,
                ratio = 0f,
                percent = 0,
                level = ContextUsageLevel.OK,
            )
        }
        val warn = warnPercent.coerceAtMost(dangerPercent - 1)
        val ratio = used.toFloat() / windowTokens.toFloat()
        val percent = (used.toLong() * 100L / windowTokens.toLong()).toInt()
        val level = when {
            percent >= dangerPercent -> ContextUsageLevel.DANGER
            percent >= warn -> ContextUsageLevel.WARN
            else -> ContextUsageLevel.OK
        }
        return ContextUsageState(
            usedTokens = used,
            windowTokens = windowTokens,
            ratio = ratio,
            percent = percent,
            level = level,
        )
    }

    /** Group digits by 3 with commas without touching the locale. */
    fun formatTokens(tokens: Int): String {
        val raw = tokens.toString()
        if (raw.length <= 3) return raw
        val sign = if (raw.startsWith('-')) "-" else ""
        val digits = raw.removePrefix("-")
        val grouped = digits.reversed().chunked(3).joinToString(",").reversed()
        return sign + grouped
    }

    /**
     * Window-relative warning used by the conversation size dialog: true at >= 90% of the
     * resolved window. Falls back to the legacy absolute threshold when the window is
     * unknown (windowTokens == null).
     */
    fun exceedsWindowThreshold(tokens: Int, windowTokens: Int?, legacyThreshold: Int): Boolean {
        if (windowTokens == null || windowTokens <= 0) return tokens > legacyThreshold
        return tokens.toLong() * 10L >= windowTokens.toLong() * 9L
    }
}
