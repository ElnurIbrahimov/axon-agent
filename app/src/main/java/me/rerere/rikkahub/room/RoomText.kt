package me.rerere.rikkahub.room

import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage

/** Display helpers for room messages (pure). */
object RoomText {

    /** Messages from one agent closer together than this share one header. */
    const val GROUP_WINDOW_MS = 3 * 60 * 1000L

    /**
     * A member's name wherever a room shows it (top bar, drawer row, faces, error card, settings):
     * a blank name reads as [defaultName], the app's own "Default assistant".
     */
    fun memberName(name: String, defaultName: String): String = name.ifBlank { defaultName }

    /**
     * Every assistant's name as a room shows it ([memberName]), by id: the names a round routes
     * "@…" over, so "@Default assistant" reaches the nameless member the To-line shows.
     */
    fun memberNames(assistants: List<me.rerere.rikkahub.data.model.Assistant>, defaultName: String): Map<kotlin.uuid.Uuid, String> =
        assistants.associate { it.id to memberName(it.name, defaultName) }

    /** The English default name: "@Default assistant" reaches the nameless member in any UI language. */
    const val DEFAULT_MEMBER_NAME_EN = "Default assistant"

    /**
     * The names that all mean the nameless member: the English one and the one his UI shows now.
     * [RoomMention] routes "@" over each of them.
     */
    @Volatile
    var defaultMemberNames: Set<String> = setOf(DEFAULT_MEMBER_NAME_EN)
        private set

    /**
     * Takes [localized] (his UI's "Default assistant", read each round, so a language change is seen
     * at once) as the nameless member's name, keeping the English one routable; returns [localized].
     */
    fun useDefaultMemberName(localized: String): String {
        defaultMemberNames = setOf(DEFAULT_MEMBER_NAME_EN, localized.trim()).filter { it.isNotEmpty() }.toSet()
        return localized
    }

    /**
     * Removes a leaked label of the speaker's OWN name from the start of its reply
     * ("[Marianne]: Sure", "**Marianne:** Sure", "Marianne — Sure" -> "Sure"). Only the speaker's
     * own name: "Rex: …" written by Marianne is not hers to hide.
     */
    fun stripSpeakerPrefix(text: String, ownName: String): String {
        val name = ownName.trim()
        if (name.isEmpty()) return text
        val pattern = Regex(
            """^\s*(?:\*\*|__)?\[?\s*${Regex.escape(name)}\s*\]?(?:\*\*|__)?\s*(?:[:：\-–—]|\]\s*)\s*(?:\*\*|__)?\s*""",
            RegexOption.IGNORE_CASE,
        )
        val match = pattern.find(text) ?: return text
        // "Marianne's plan" and "Marianne said" keep their name: a label ends in a separator.
        return text.substring(match.range.last + 1)
    }

    /**
     * The draft addressed to [recipient] (a member's name; null = everyone): every leading
     * mention ("@rex, @Mia hi", "@all hi") goes, and the recipient's leads instead.
     */
    fun readdress(draft: String, members: List<kotlin.uuid.Uuid>, names: Map<kotlin.uuid.Uuid, String>, recipient: String?): String {
        var rest = draft.trimStart()
        while (true) {
            val first = RoomMention.mentions(rest, members, names).firstOrNull()
            if (first == null || first.start != 0) break
            rest = rest.substring(first.end).trimStart { it.isWhitespace() || it == ',' || it == ':' || it == ';' }
        }
        return if (recipient == null) rest else "@$recipient $rest"
    }

    /** The link target a rendered @mention carries: the member and its colour (ARGB hex). */
    const val MENTION_SCHEME = "axon-agent:"

    private val CODE = Regex("```[\\s\\S]*?(?:```|$)|~~~[\\s\\S]*?(?:~~~|$)|`[^`\\n]*`")

    /**
     * Turns `@Rex` in a reply into a markdown link the renderer draws in Rex's colour. Code
     * (fenced or inline) is left alone, and only real members are linked.
     */
    fun linkifyMentions(text: String, members: List<kotlin.uuid.Uuid>, names: Map<kotlin.uuid.Uuid, String>, inkArgb: (kotlin.uuid.Uuid) -> Int?): String {
        if ('@' !in text) return text
        val code = CODE.findAll(text).map { it.range }.toList()
        val mentions = RoomMention.mentions(text, members, names)
            .filter { m -> m.member != null && code.none { m.start in it } && !insideLinkOrUrl(text, m.start) }
        if (mentions.isEmpty()) return text
        val out = StringBuilder()
        var at = 0
        mentions.forEach { m ->
            val argb = inkArgb(m.member!!) ?: return@forEach
            out.append(text, at, m.start)
            out.append('[').append(text, m.start, m.end).append("](")
                .append(MENTION_SCHEME).append(m.member).append('/').append(Integer.toHexString(argb)).append(')')
            at = m.end
        }
        return out.append(text, at, text.length).toString()
    }

    /** An `@` that is image syntax (`!@`), escaped, part of a path, or inside a URL's word. */
    private fun insideLinkOrUrl(text: String, at: Int): Boolean {
        val before = text.getOrNull(at - 1)
        if (before == '!' || before == '\\' || before == '/') return true
        var wordStart = at
        while (wordStart > 0 && !text[wordStart - 1].isWhitespace()) wordStart--
        val word = text.substring(wordStart, at)
        return "://" in word || word.startsWith("www.") || '[' in word || '(' in word
    }

    /** The colour a [MENTION_SCHEME] link asks for, or null for any other link. */
    fun mentionColour(destination: String): Int? {
        if (!destination.startsWith(MENTION_SCHEME)) return null
        val hex = destination.substringAfterLast('/', "")
        return hex.toLongOrNull(16)?.toInt()
    }

    /**
     * Whether [current] continues [previous]'s turn: both by the same agent, neither a room
     * marker, and less than [GROUP_WINDOW_MS] apart. Its header is then left out.
     */
    fun continues(previous: UIMessage?, current: UIMessage): Boolean {
        if (previous == null) return false
        if (previous.role != MessageRole.ASSISTANT || current.role != MessageRole.ASSISTANT) return false
        if (RoomPass.isDropped(previous) || RoomPass.isDropped(current)) return false
        if (previous.speakerId != current.speakerId) return false
        val zone = TimeZone.currentSystemDefault()
        val gap = current.createdAt.toInstant(zone).toEpochMilliseconds() -
            previous.createdAt.toInstant(zone).toEpochMilliseconds()
        return gap in 0 until GROUP_WINDOW_MS
    }
}
