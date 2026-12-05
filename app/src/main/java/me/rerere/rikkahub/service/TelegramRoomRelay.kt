package me.rerere.rikkahub.service

import kotlinx.coroutines.CancellationException
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.room.EmojiText
import me.rerere.rikkahub.room.MemberState
import me.rerere.rikkahub.room.RoomMindChange
import me.rerere.rikkahub.room.RoomPass
import me.rerere.rikkahub.room.RoomPresence
import me.rerere.rikkahub.room.RoomProjection
import me.rerere.rikkahub.ui.components.message.cleanShareText
import kotlin.uuid.Uuid

/**
 * A room over Telegram as a real group (B6): each agent's finished reply is its own message under
 * its name, in the order the replies finished, and the members' emoji on a reply become one
 * Telegram reaction where the Bot API allows it, else one short line after the round. Pure:
 * [TelegramTurnBridge] reads the room and posts.
 */
internal object TelegramRoomRelay {

    /** One reply of this turn as Telegram sees it: [done] = finished in the round. */
    data class Reply(val id: Uuid, val name: String, val text: String, val done: Boolean, val parked: Boolean)

    /** A reply already in Telegram ([telegramId] null: Telegram gave no message) and its reactions, (name, emoji). */
    data class Target(val telegramId: Long?, val reactions: List<Pair<String, String>>)

    private const val FALLBACK_NAME = "Agent"
    private const val FOLDED_REASON = "duplicate"
    private const val OWNER = "owner"
    private const val OWNER_THANKS = "ack"

    /** A member is through with its turn: its replies in the presence are final. */
    private val SETTLED = setOf(MemberState.DONE, MemberState.PASSED, MemberState.REACTED, MemberState.FAILED, MemberState.STOPPED)

    /** ASCII punctuation, each escaped with a backslash so a name never reads as markdown or HTML. */
    private val MARKDOWN_PUNCTUATION = Regex("[!-/:-@\\[-`{-~]")

    /**
     * The emoji a bot may set as a reaction (Bot API, ReactionTypeEmoji), in Telegram's own form,
     * keyed by [EmojiText.plain] so a skin tone or an emoji selector still matches.
     */
    private val TELEGRAM_REACTIONS: Map<String, String> = listOf(
        "❤", "👍", "👎", "🔥", "🥰", "👏", "😁", "🤔", "🤯", "😱", "🤬", "😢", "🎉", "🤩", "🤮", "💩",
        "🙏", "👌", "🕊", "🤡", "🥱", "🥴", "😍", "🐳", "❤‍🔥", "🌚", "🌭", "💯", "🤣", "⚡", "🍌",
        "🏆", "💔", "🤨", "😐", "🍓", "🍾", "💋", "🖕", "😈", "😴", "😭", "🤓", "👻", "👨‍💻", "👀",
        "🎃", "🙈", "😇", "😨", "🤝", "✍", "🤗", "🫡", "🎅", "🎄", "☃", "💅", "🤪", "🗿", "🆒", "💘",
        "🙉", "🦄", "😘", "💊", "🙊", "😎", "👾", "🤷‍♂", "🤷", "🤷‍♀", "😡",
    ).associateBy { EmojiText.plain(it) }

    /**
     * A reply's message: the agent's name in bold on its own line, then its words. Markdown, as
     * everything the bot posts, rendered to Telegram's HTML on the way out; the name on its own
     * line lets a reply open with a heading, a list or code.
     */
    fun format(name: String, text: String): String {
        val oneLine = name.lines().joinToString(" ") { it.trim() }.trim()
        return "**${oneLine.replace(MARKDOWN_PUNCTUATION) { "\\" + it.value }}**\n$text"
    }

    /**
     * This turn's replies, in the room's order: an agent's words only (no whisper, no pass or
     * failure marker, no repeat folded under another reply; those count as its "agrees").
     * [turn] is the turn's own messages, from the owner's message on.
     */
    fun replies(turn: List<UIMessage>, presence: RoomPresence, host: Uuid, names: Map<Uuid, String>): List<Reply> =
        turn.filter { message ->
            message.role == MessageRole.ASSISTANT && RoomProjection.whisperFor(message, host) == null &&
                !RoomPass.isDropped(message) &&
                message.annotations.none { it is UIMessageAnnotation.RoomTurn && it.reason == FOLDED_REASON }
        }.map { message ->
            val member = message.speakerId ?: host
            val raw = message.parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }
            // A reply still being written may open with its "CHANGED: …" (stripped once it is done).
            val words = if (RoomMindChange.mayCarry(message)) RoomMindChange.withoutMarker(raw, names[member].orEmpty()) else raw
            val parked = message.parts.any { it is UIMessagePart.Tool && it.isPending }
            val own = presence.members[member]
            val done = !parked && message.id !in presence.typingIn &&
                own != null && message.id in own.messageIds && own.state in SETTLED
            Reply(message.id, nameOf(member, names), cleanShareText(words, message.parts).trim(), done, parked)
        }

    /**
     * The replies to post now, in order: the finished ones up to the first still being written
     * (it holds the ones after it back, so they arrive in the order they finished). One waiting
     * on an approval holds nobody back and posts once it is done. [roundOver]: everything left.
     * A reply with no words never posts.
     */
    fun toPost(replies: List<Reply>, posted: Set<Uuid>, roundOver: Boolean): List<Reply> {
        val out = mutableListOf<Reply>()
        for (reply in replies) {
            if (reply.id in posted) continue
            if (!roundOver && !reply.done) {
                if (reply.parked) continue else break
            }
            if (reply.text.isNotBlank()) out += reply
        }
        return out
    }

    /** The reply being written now, for the bot's placeholder while nothing is posted yet. */
    fun preview(replies: List<Reply>, posted: Set<Uuid>): Reply? =
        replies.firstOrNull { it.id !in posted && !it.parked && it.text.isNotBlank() }

    /**
     * The one reaction to set when every emoji in [emojis] is the same one (as Task 7 stores them:
     * [EmojiText.reaction]) and Telegram offers it, in Telegram's own form; null when they differ,
     * there are none, or Telegram does not offer it.
     */
    fun sharedReaction(emojis: List<String>): String? {
        val shared = emojis.map { EmojiText.reaction(it) }.distinct().singleOrNull() ?: return null
        return TELEGRAM_REACTIONS[EmojiText.plain(shared)]
    }

    /** The members' reactions on [message], (name, emoji) in order: an emoji, an agreement, a folded repeat; never the owner's. */
    fun reactionsOn(message: UIMessage, names: Map<Uuid, String>): List<Pair<String, String>> =
        message.annotations.filterIsInstance<UIMessageAnnotation.Reactions>().flatMap { it.items }
            .filter { it.from != OWNER && it.kind != OWNER_THANKS && it.kind != me.rerere.rikkahub.room.RoomPass.REACTION_KIND }
            .mapNotNull { reaction -> memberId(reaction.from)?.let { nameOf(it, names) to reaction.emoji } }

    /** "Rex 👍 · Juno ❤️". */
    fun batchedLine(reactions: List<Pair<String, String>>): String =
        reactions.joinToString(" · ") { (name, emoji) -> "$name $emoji" }

    /**
     * Each reply's reactions: one shared emoji Telegram offers is set on its message with [react];
     * the rest (mixed emoji, one Telegram does not offer, a refused or failed call, a reply
     * Telegram never took) go into one line. Returns that line, or null when there is none.
     */
    suspend fun settleReactions(targets: List<Target>, react: suspend (Long, String) -> Boolean): String? {
        val unset = mutableListOf<Pair<String, String>>()
        for (target in targets) {
            if (target.reactions.isEmpty()) continue
            val emoji = sharedReaction(target.reactions.map { it.second })
            val set = target.telegramId != null && emoji != null && try {
                react(target.telegramId, emoji)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
            if (!set) unset += target.reactions
        }
        return unset.takeIf { it.isNotEmpty() }?.let(::batchedLine)
    }

    private fun nameOf(member: Uuid, names: Map<Uuid, String>): String =
        names[member]?.takeIf { it.isNotBlank() } ?: FALLBACK_NAME

    private fun memberId(raw: String): Uuid? = try {
        Uuid.parse(raw)
    } catch (_: IllegalArgumentException) {
        null
    }
}
