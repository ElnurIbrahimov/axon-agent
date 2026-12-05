package me.rerere.rikkahub.data.ai

/**
 * Style mirroring, fully local: a small rolling window of the user's own
 * messages is analyzed (no LLM, no persistence) into a compact directive so the assistant
 * adapts to HOW the user writes (length, emoji, formality, language mixing) the way it
 * already adapts to what they know. A manual override on the assistant always wins; the
 * assistant detail page edits it and Reset falls back to the derived hint.
 */

/** Cap on the stored/edited directive text (also the injected length). */
internal const val STYLE_DIRECTIVE_MAX_CHARS = 240

/** How many of the user's latest messages feed the analysis. */
internal const val STYLE_WINDOW_SIZE = 24

/** Below this many samples any derived directive is guesswork. */
internal const val STYLE_MIN_SAMPLES = 5

/** Per-assistant rolling window of the user's own messages. */
class StyleTracker {
    private val windows = java.util.concurrent.ConcurrentHashMap<String, ArrayDeque<String>>()
    private val lastSeen = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** Records one user message; consecutive duplicates (regenerates) are ignored. */
    fun record(assistantId: String, text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || trimmed.length > 4_000) return
        if (lastSeen[assistantId] == trimmed) return
        lastSeen[assistantId] = trimmed
        val window = windows.computeIfAbsent(assistantId) { ArrayDeque() }
        synchronized(window) {
            window.addLast(trimmed)
            while (window.size > STYLE_WINDOW_SIZE) window.removeFirst()
        }
    }

    fun samplesFor(assistantId: String): List<String> =
        windows[assistantId]?.let { window -> synchronized(window) { window.toList() } } ?: emptyList()

    /** The derived directive for an assistant, or null when the window is too thin. */
    fun directiveFor(assistantId: String, room: Boolean = false): String? =
        deriveStyleDirective(analyzeStyle(samplesFor(assistantId)), room)

    companion object {
        /** One process-wide tracker (the loop and the UI both read it). */
        val shared = StyleTracker()
    }
}

/** Per-message features aggregated over the window. */
internal data class StyleSignals(
    val sampleCount: Int,
    val averageLength: Int,
    val emojiRate: Double,
    val casualRate: Double,
    val cyrillicRate: Double,
    val azeriRate: Double,
)

private val EMOJI = Regex("[\\x{1F300}-\\x{1FAFF}\\x{2600}-\\x{27BF}\\x{FE0F}]")
private val CYRILLIC = Regex("[\\x{0400}-\\x{04FF}]")
private val AZERI = Regex("[əğıöşüçƏĞİÖŞÜÇ]")
private val CASUAL_MARKER = Regex("(?i)\\b(hey|hi|thanks|thx|pls|lol|yeah|ok)\\b")

internal fun analyzeStyle(samples: List<String>): StyleSignals {
    if (samples.isEmpty()) return StyleSignals(0, 0, 0.0, 0.0, 0.0, 0.0)
    val n = samples.size
    val averageLength = samples.sumOf { it.length } / n
    val emojiRate = samples.count { EMOJI.containsMatchIn(it) }.toDouble() / n
    val casualRate = samples.count { sample ->
        val head = sample.trim().firstOrNull()
        (head != null && head.isLowerCase()) || CASUAL_MARKER.containsMatchIn(sample)
    }.toDouble() / n
    val cyrillicRate = samples.count { CYRILLIC.containsMatchIn(it) }.toDouble() / n
    val azeriRate = samples.count { AZERI.containsMatchIn(it) }.toDouble() / n
    return StyleSignals(n, averageLength, emojiRate, casualRate, cyrillicRate, azeriRate)
}

/** Imperative hints for the system prompt; null when nothing stands out. */
internal fun deriveStyleDirective(signals: StyleSignals, room: Boolean = false): String? {
    if (signals.sampleCount < STYLE_MIN_SAMPLES) return null
    val parts = mutableListOf<String>()
    // In a room each character's length is its own: his short "hey" is no reason to clip them.
    when {
        room -> Unit
        signals.averageLength < 60 -> parts += "keep replies tight and scannable (their messages are short and quick)"
        signals.averageLength > 400 -> parts += "depth beats brevity (their messages are long and detailed)"
    }
    when {
        signals.emojiRate >= 0.3 -> parts += "emoji are welcome"
        signals.emojiRate <= 0.05 -> parts += "avoid emoji"
    }
    if (signals.casualRate >= 0.5) parts += "keep the register casual - contractions, no stiff formality"
    if (signals.azeriRate >= 0.2 || signals.cyrillicRate >= 0.2) {
        parts += "reply in the language of the moment - they mix Azerbaijani, Russian and English"
    }
    if (parts.isEmpty()) return null
    return parts.joinToString("; ").replaceFirstChar { it.uppercase() } + "."
}

/** Prompt block for the derived/overridden directive ("" when absent). */
internal fun buildStylePrompt(directive: String?): String {
    val text = directive?.trim().orEmpty()
    if (text.isBlank()) return ""
    return buildString {
        appendLine()
        append("**Communication style**")
        appendLine()
        append("Mirror the user's own habits: ")
        append(text.take(STYLE_DIRECTIVE_MAX_CHARS))
        appendLine()
    }
}
