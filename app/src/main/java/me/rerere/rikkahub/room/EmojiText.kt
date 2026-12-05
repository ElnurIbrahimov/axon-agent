package me.rerere.rikkahub.room

/**
 * Emoji found by code point ranges, not by a regex property class: `\p{Extended_Pictographic}`
 * behaves differently on the desktop JVM and on Android's regex engine.
 */
object EmojiText {

    private fun isBase(cp: Int): Boolean =
        cp in 0x1F300..0x1FAFF || cp in 0x2600..0x27BF || cp in 0x1F000..0x1F2FF ||
            cp in 0x2B00..0x2BFF || cp in 0x2190..0x21FF ||
            cp == 0x3030 || cp == 0x303D || cp == 0x3297 || cp == 0x3299 ||
            cp == 0x00A9 || cp == 0x00AE || cp == 0x203C || cp == 0x2049 || cp == 0x2122 || cp == 0x2139

    private fun isModifier(cp: Int): Boolean =
        cp == 0xFE0F || cp in 0x1F3FB..0x1F3FF || cp == 0x20E3 || cp in 0xE0020..0xE007F

    private fun isRegional(cp: Int): Boolean = cp in 0x1F1E6..0x1F1FF

    private const val ZWJ = 0x200D

    /** U+FE0F: draw the symbol before it as an emoji, not as text. */
    private val EMOJI_SELECTOR = String(Character.toChars(0xFE0F))

    /**
     * The emoji clusters in [text] (a family, a flag, a thumbs-up with skin tone each count as
     * one), and the text with every cluster replaced by a space.
     */
    fun split(text: String): Pair<List<String>, String> {
        val clusters = mutableListOf<String>()
        val rest = StringBuilder()
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            if (!isBase(cp) && !isRegional(cp)) {
                rest.appendCodePoint(cp)
                i += Character.charCount(cp)
                continue
            }
            val start = i
            i += Character.charCount(cp)
            if (isRegional(cp) && i < text.length && isRegional(text.codePointAt(i))) {
                i += Character.charCount(text.codePointAt(i))
            }
            while (i < text.length) {
                val next = text.codePointAt(i)
                when {
                    isModifier(next) -> i += Character.charCount(next)
                    next == ZWJ && i + 1 < text.length -> {
                        i += Character.charCount(next)
                        val joined = text.codePointAt(i)
                        i += Character.charCount(joined)
                    }
                    else -> break
                }
            }
            clusters += text.substring(start, i)
            rest.append(' ')
        }
        return clusters to rest.toString()
    }

    /** The clusters when [text] is nothing but 1..[max] emoji (spaces allowed); otherwise null. */
    fun onlyEmoji(text: String, max: Int = 3): List<String>? {
        val (clusters, rest) = split(text.trim())
        return clusters.takeIf { it.isNotEmpty() && it.size <= max && rest.isBlank() }
    }

    /** One emoji without variation selector or skin tone, for comparing ("👍🏽" -> "👍"). */
    fun plain(cluster: String): String = buildString {
        var i = 0
        while (i < cluster.length) {
            val cp = cluster.codePointAt(i)
            if (cp != 0xFE0F && cp !in 0x1F3FB..0x1F3FF) appendCodePoint(cp)
            i += Character.charCount(cp)
        }
    }

    /**
     * One emoji as a reaction stores it: [plain] ("👍🏽" and "👍️" become "👍", so they count as
     * agreement and share one chip), with the emoji selector put back on a lone older symbol that
     * would otherwise draw as text ("❤" stays "❤️").
     */
    fun reaction(cluster: String): String {
        val plain = plain(cluster)
        val single = plain.codePointCount(0, plain.length) == 1
        return if (single && plain.codePointAt(0) < 0x1F000) plain + EMOJI_SELECTOR else plain
    }
}
