package me.rerere.rikkahub.room

import kotlin.uuid.Uuid

/**
 * audit/rooms P3 - `@Name` parsing over a room's roster.
 *
 * Two rules drive the implementation:
 *
 *  - **No `\b`.** Kotlin's `\b` is ASCII-only, so `@İlqar` or `@Şəbnəm` would never match a
 *    word boundary. Boundaries here are checked with [Character.isLetterOrDigit] on the
 *    characters around the match, which is Unicode-aware.
 *  - **Longest name first.** A roster with `Writer` and `Writer Bot` must resolve `@Writer Bot`
 *    to the longer member; trying the shorter one first would swallow the prefix and leave
 *    ` Bot` behind as ordinary text.
 *
 * The parser is deliberately a scanner rather than a regex: the names come from user-authored
 * settings and cannot be trusted as pattern text.
 */
object RoomMention {

    private const val TRIGGER = '@'

    /** `@everyone` / `@all` wake the whole roster - the only mention that is not a member name. */
    private val EVERYONE = setOf("everyone", "all")

    private val WHITESPACE = Regex("\\s+")

    /**
     * Members named in [text], in the order they were named (not roster order), deduplicated.
     * Unknown names are ignored: typing `@Ghost` when no such assistant exists yields nothing,
     * which is exactly what the user sees.
     */
    fun parse(text: String, members: List<Uuid>, names: Map<Uuid, String>): List<Uuid> {
        val found = LinkedHashSet<Uuid>()
        mentions(text, members, names).forEach { mention ->
            if (mention.everyone) members.forEach { found += it } else mention.member?.let { found += it }
        }
        return found.toList()
    }

    /** One `@…` in a text: a member, or `@everyone`; [start] is the `@`, [end] is exclusive. */
    data class Mention(val member: Uuid?, val everyone: Boolean, val start: Int, val end: Int)

    /** Every mention in [text], in order, with where it sits (hand-off detection reads the sentence). */
    fun mentions(text: String, members: List<Uuid>, names: Map<Uuid, String>): List<Mention> {
        if (text.isEmpty() || members.isEmpty()) return emptyList()
        val defaults = RoomText.defaultMemberNames
        val roster = members.flatMap { id ->
            val name = names[id]?.trim().orEmpty()
            when {
                name.isEmpty() -> emptyList()
                // The nameless member answers to the English default name and his UI's one.
                defaults.any { it.equals(name, ignoreCase = true) } -> (defaults + name).map { Candidate(id, it) }
                else -> listOf(Candidate(id, name))
            }
        }.distinctBy { it.id to it.name }.sortedByDescending { it.name.length }
        // "@Leonie" for "Leonie Whitfield": a first name counts when no other member has it.
        val firstNames = roster.mapNotNull { candidate ->
            candidate.name.split(WHITESPACE).takeIf { it.size > 1 }?.first()?.let { Candidate(candidate.id, it) }
        }.groupBy { it.name.lowercase() }
            .filter { (first, same) -> same.size == 1 && roster.none { it.name.lowercase() == first } }
            .map { it.value.single() }
        val found = mutableListOf<Mention>()
        var index = 0
        while (index < text.length) {
            if (text[index] != TRIGGER || (index > 0 && blocksTrigger(text[index - 1]))) {
                index++
                continue
            }
            val start = index + 1
            val candidate = roster.firstOrNull { it.matchesAt(text, start) }
            if (candidate != null) {
                found += Mention(candidate.id, everyone = false, start = index, end = start + candidate.name.length)
                index = start + candidate.name.length
                continue
            }
            val word = wordAt(text, start)
            if (EVERYONE.contains(word.lowercase())) {
                found += Mention(null, everyone = true, start = index, end = start + word.length)
                index = start + word.length
                continue
            }
            val first = firstNames.firstOrNull { it.matchesAt(text, start) }
            if (first != null) {
                found += Mention(first.id, everyone = false, start = index, end = start + first.name.length)
                index = start + first.name.length
                continue
            }
            index = start
        }
        return found
    }

    /**
     * Whether [text] names [name] as a whole word, with or without a leading `@`, in any case: his
     * "Critic, check the plan" as much as "@Critic". The looser reading "only when I name it" uses
     * (moved here from the sub-agent engine in B7, so the app has one name parser). Boundaries are
     * Unicode-aware, as in [mentions].
     */
    fun namesLoosely(text: String, name: String): Boolean {
        val wanted = name.trim().removePrefix("@")
        if (wanted.isEmpty()) return false
        var from = 0
        while (true) {
            val at = text.indexOf(wanted, from, ignoreCase = true)
            if (at < 0) return false
            val before = text.getOrNull(at - 1)
            val after = text.getOrNull(at + wanted.length)
            if ((before == null || !isNameChar(before)) && (after == null || !isNameChar(after))) return true
            from = at + 1
        }
    }

    private class Candidate(val id: Uuid, val name: String) {
        fun matchesAt(text: String, start: Int): Boolean {
            val end = start + name.length
            if (end > text.length) return false
            if (!text.regionMatches(start, name, 0, name.length, ignoreCase = true)) return false
            // The name must END here: `@Writer` must not match inside `@WriterBot`.
            val after = text.getOrNull(end) ?: return true
            return !isNameChar(after)
        }
    }

    private fun wordAt(text: String, start: Int): String {
        var end = start
        while (end < text.length && isNameChar(text[end])) end++
        return text.substring(start, end)
    }

    /** A character that could continue a name - used for both boundary checks. */
    private fun isNameChar(char: Char): Boolean = char.isLetterOrDigit() || char == '_'

    /**
     * May this character sit immediately BEFORE a trigger and still leave
     * the trigger as an `@`?
     *
     * A Latin letter does not: `user@host` is an address, not a mention. An ideograph does,
     * because CJK prose has no spaces - `请问@助手 你说` is a sentence with a mention in it, and
     * the old rule made every such mention invisible.
     */
    private fun blocksTrigger(char: Char): Boolean = isNameChar(char) && !isIdeograph(char)

    private fun isIdeograph(char: Char): Boolean {
        val code = char.code
        return code in 0x3040..0x30FF || // hiragana, katakana
            code in 0x3400..0x4DBF || // CJK extension A
            code in 0x4E00..0x9FFF || // CJK unified ideographs
            code in 0xF900..0xFAFF || // CJK compatibility ideographs
            code in 0xAC00..0xD7AF // hangul syllables
    }
}
