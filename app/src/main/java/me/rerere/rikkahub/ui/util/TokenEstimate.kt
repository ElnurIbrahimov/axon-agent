package me.rerere.rikkahub.ui.util

/**
 * The streaming readout was `characters / 4 / seconds`, with the
 * divisor hardcoded to the English-prose heuristic. This app is Chinese-first: CJK text runs at
 * roughly 1-1.5 characters per token, so the displayed rate was low by 3-4x on the primary
 * language. Nothing is tokenised here either, but at least the estimate now knows what script it
 * is looking at.
 *
 * Deliberately an estimate and labelled as one; a real count needs provider usage, which arrives
 * only at the end of a stream.
 */
internal fun estimatedTokenCount(text: String): Double {
    if (text.isEmpty()) return 0.0
    var cjk = 0
    var other = 0
    var i = 0
    while (i < text.length) {
        val cp = text.codePointAt(i)
        when {
            isCjk(cp) -> cjk++
            cp == '\n'.code || cp == '\r'.code || cp == ' '.code || cp == '\t'.code -> Unit
            else -> other++
        }
        i += Character.charCount(cp)
    }
    // CJK: ~0.8 tokens per character (1-1.5 chars/token). Latin: ~0.25 tokens per character.
    return cjk * 0.8 + other * 0.25
}

private fun isCjk(cp: Int): Boolean =
    (cp in 0x3040..0x30FF) ||   // Hiragana, Katakana
        (cp in 0x3400..0x4DBF) || // CJK Extension A
        (cp in 0x4E00..0x9FFF) || // CJK Unified Ideographs
        (cp in 0xF900..0xFAFF) || // CJK Compatibility Ideographs
        (cp in 0xAC00..0xD7AF) || // Hangul syllables
        (cp in 0x20000..0x2FA1F)  // CJK Extensions B-F
