package me.rerere.rikkahub.ui.components.ai.completion

import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.UserAccount
import me.rerere.rikkahub.data.model.Assistant
import kotlin.uuid.Uuid

/**
 * audit/rooms P4 - `@` completion over a room's members.
 *
 * The scheduler (P3) decides who is woken by parsing `@Name` out of the sent text, so the
 * composer's job is only to make the correct spelling the easiest thing to type. Two details
 * matter:
 *
 *  - the insert text ends with a space, because a mention glued to the next word (`@Writercheck`)
 *    fails to parse - the parser needs a boundary, so the completion provides one;
 *  - `@everyone` is offered explicitly. It is the one mention that is not a member name, and
 *    without a chip for it nobody would guess it exists.
 *
 * Members are scored above the conversation palette (which shares the `@` trigger): in a room,
 * naming a participant is the common case, pointing at another chat is the rare one.
 */
class RoomMentionCompletionProvider(
    private val members: List<RoomMentionCandidate>,
) : ChatCompletionProvider {

    override val id: String = "room-members"

    override suspend fun complete(context: ChatCompletionContext): ChatCompletionList? {
        if (context.hasSelection) return null
        val mention = findMention(context.text, context.cursor, '@')
            ?: findRoomMention(context.text, context.cursor, members.map { it.name })
            ?: return null
        val items = RoomMentionPalette.items(members, mention.query)
        if (items.isEmpty()) return null
        return ChatCompletionList(
            providerId = id,
            replacementRange = mention.range,
            items = items.map { item ->
                ChatCompletionItem(
                    label = item.label,
                    insertText = item.insertText,
                    detail = item.detail,
                    icon = HugeIcons.UserAccount,
                    sortScore = item.sortScore,
                    agentId = item.memberId,
                )
            },
        )
    }
}

/**
 * The `@` palette over a room's [members], or null outside a room ([inRoom] false) or while it
 * has nobody to name, so a 1:1 chat never suggests room members.
 */
fun roomMentionProvider(inRoom: Boolean, members: List<Assistant>): ChatCompletionProvider? =
    if (!inRoom || members.isEmpty()) null else RoomMentionCompletionProvider(members.map { RoomMentionCandidate(it.id, it.name) })

/** A room member as the palette needs it: stable id + the name the parser will match. */
data class RoomMentionCandidate(val id: Uuid, val name: String)

data class RoomMentionItem(
    val label: String,
    val insertText: String,
    val sortScore: Int,
    val detail: String? = null,
    val memberId: Uuid? = null,
)

/**
 * A mention whose name has spaces ("@Writer B|" for "Writer Bot"): the plain finder stops at
 * the first space. The query may span spaces while some member's name still starts with it.
 */
internal fun findRoomMention(text: String, cursor: Int, names: List<String>): Mention? {
    if (cursor < 0 || cursor > text.length) return null
    val prefix = text.substring(0, cursor)
    val start = prefix.lastIndexOf('@')
    if (start < 0 || cursor - start > MAX_NAME_QUERY) return null
    if (start > 0 && !text[start - 1].isMentionBoundary()) return null
    val query = prefix.substring(start + 1)
    if ('\n' in query || query.isBlank()) return null
    if (names.none { it.startsWith(query, ignoreCase = true) && it.length > query.length }) return null
    return Mention(query = query, range = androidx.compose.ui.text.TextRange(start, cursor))
}

private const val MAX_NAME_QUERY = 41

/**
 * Pure selection so the behaviour is testable without Compose: which members match [query],
 * in what order, and with what score.
 *
 * Order is the roster's (host first): the host is the member most often addressed, and a
 * list that reorders itself while the user types is worse than a stable one.
 */
object RoomMentionPalette {

    const val EVERYONE = "everyone"

    fun items(members: List<RoomMentionCandidate>, query: String): List<RoomMentionItem> {
        val trimmed = query.trim()
        val named = members
            .filter { it.name.isNotBlank() }
            .filter { trimmed.isEmpty() || it.name.contains(trimmed, ignoreCase = true) }
            .mapIndexed { index, member ->
                RoomMentionItem(
                    label = member.name,
                    insertText = "@${member.name} ",
                    memberId = member.id,
                    // Matching on a typed fragment outranks the conversation palette (800-ish);
                    // the blank-@ case stays behind it so a plain "@" still suggests chats.
                    sortScore = if (trimmed.isEmpty()) 60 - index else 900 - index,
                )
            }
        val everyone = if (trimmed.isEmpty() || EVERYONE.startsWith(trimmed, ignoreCase = true)) {
            listOf(
                RoomMentionItem(
                    label = "@$EVERYONE",
                    insertText = "@$EVERYONE ",
                    sortScore = if (trimmed.isEmpty()) 50 else 890,
                    detail = null,
                )
            )
        } else {
            emptyList()
        }
        return named + everyone
    }
}
