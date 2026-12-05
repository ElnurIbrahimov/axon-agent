package me.rerere.rikkahub.ui.components.ai.completion

import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Zap
import me.rerere.rikkahub.data.model.QuickMessage

/**
 * SOTA plan 4.2 - "/" completion over the assistant's quick messages (the existing
 * snippet store + editor). Typing "/" (optionally followed by a title fragment) lists
 * matches; picking one inserts the snippet's content into the composer.
 */
class QuickMessageCompletionProvider(
    private val quickMessages: List<QuickMessage>,
) : ChatCompletionProvider {

    override val id: String = "quick_messages"

    override suspend fun complete(context: ChatCompletionContext): ChatCompletionList? {
        if (context.hasSelection || quickMessages.isEmpty()) return null
        val mention = findMention(context.text, context.cursor, '/') ?: return null
        val query = mention.query.lowercase()

        val items = quickMessages.asSequence()
            .mapNotNull { message ->
                val title = message.title.ifBlank { message.content.take(40) }
                val score = when {
                    query.isBlank() -> 1
                    title.lowercase().startsWith(query) -> 900
                    title.lowercase().contains(query) -> 700
                    message.content.lowercase().contains(query) -> 400
                    else -> return@mapNotNull null
                }
                ChatCompletionItem(
                    label = title,
                    insertText = message.content,
                    detail = message.content.replace('\n', ' ').take(80),
                    icon = HugeIcons.Zap,
                    sortScore = score,
                )
            }
            .sortedWith(
                compareByDescending<ChatCompletionItem> { it.sortScore }
                    .thenBy { it.label.length }
                    .thenBy { it.label.lowercase() }
            )
            .take(8)
            .toList()

        if (items.isEmpty()) return null
        return ChatCompletionList(providerId = id, replacementRange = mention.range, items = items)
    }
}
