package me.rerere.rikkahub.ui.components.ai.completion

import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.UserGroup
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.subagent.SubAgentProfile

/**
 * Batch 4 Team - `@` completion over the current assistant's teammates in a 1:1 chat. `@Name` in
 * his message is both the hint and his consent for that teammate's run, so the composer's job is
 * to make the right spelling the easy one: the insert ends with a space (the mention needs a
 * boundary), names with spaces complete as one, and each row says what the teammate is good at.
 * Teammates he turned off are not offered.
 */
class SubAgentMentionCompletionProvider(
    private val teammates: List<SubAgentMentionCandidate>,
) : ChatCompletionProvider {

    override val id: String = "team-members"

    override suspend fun complete(context: ChatCompletionContext): ChatCompletionList? {
        if (context.hasSelection) return null
        val mention = findMention(context.text, context.cursor, '@')
            ?: findRoomMention(context.text, context.cursor, teammates.map { it.name })
            ?: return null
        val items = SubAgentMentionPalette.items(teammates, mention.query)
        if (items.isEmpty()) return null
        return ChatCompletionList(
            providerId = id,
            replacementRange = mention.range,
            items = items.map { item ->
                ChatCompletionItem(
                    label = item.label,
                    insertText = item.insertText,
                    detail = item.detail,
                    icon = HugeIcons.UserGroup,
                    sortScore = item.sortScore,
                )
            },
        )
    }
}

/** A teammate as the palette needs it: the name the mention will carry, and its role line. */
data class SubAgentMentionCandidate(val name: String, val detail: String? = null)

/**
 * Pure selection, testable without Compose: which teammates match the typed fragment, in roster
 * order. A name that starts with the fragment outranks one that only contains it; both outrank
 * the chats palette (which shares `@`), and a bare `@` lists the whole team above recent chats.
 */
object SubAgentMentionPalette {

    fun candidatesOf(roster: List<SubAgentProfile>): List<SubAgentMentionCandidate> =
        roster
            .filter { it.enabled && it.name.isNotBlank() && '@' !in it.name }
            .map { SubAgentMentionCandidate(it.name.trim(), it.description.trim().ifBlank { null }) }

    fun items(teammates: List<SubAgentMentionCandidate>, query: String): List<RoomMentionItem> {
        val typed = query.trim()
        return teammates.mapIndexedNotNull { index, teammate ->
            val score = when {
                typed.isEmpty() -> BLANK_SCORE - index
                teammate.name.startsWith(typed, ignoreCase = true) -> PREFIX_SCORE - index
                teammate.name.contains(typed, ignoreCase = true) -> CONTAINS_SCORE - index
                else -> return@mapIndexedNotNull null
            }
            RoomMentionItem(
                label = teammate.name,
                insertText = "@${teammate.name} ",
                sortScore = score,
                detail = teammate.detail,
            )
        }
    }

    private const val BLANK_SCORE = 70
    private const val PREFIX_SCORE = 950
    private const val CONTAINS_SCORE = 910
}

/**
 * The teammate palette for a chat with [assistant]; null in a room (its members have their own
 * palette) or when the assistant has no teammate to mention.
 */
fun subAgentMentionProvider(assistant: Assistant, inRoom: Boolean): ChatCompletionProvider? {
    if (inRoom) return null
    val teammates = SubAgentMentionPalette.candidatesOf(assistant.subAgents)
    return if (teammates.isEmpty()) null else SubAgentMentionCompletionProvider(teammates)
}
