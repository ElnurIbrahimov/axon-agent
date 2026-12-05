package me.rerere.rikkahub.ui.components.ai.completion

import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Message01
import me.rerere.rikkahub.data.db.dao.ConversationDAO

/**
 * SOTA plan 4.2 - "@" completion over conversations: blank query lists the assistant's
 * recent chats, a fragment searches by title. Picking one inserts a readable pointer
 * marker (@[Title]) that the agent can resolve with the conversation_search tool.
 */
class ConversationCompletionProvider(
    private val conversationDao: ConversationDAO,
    private val assistantId: String?,
) : ChatCompletionProvider {

    override val id: String = "conversations"

    override suspend fun complete(context: ChatCompletionContext): ChatCompletionList? {
        if (context.hasSelection) return null
        val mention = findMention(context.text, context.cursor, '@') ?: return null
        val query = mention.query.trim()

        // Both queries return different row types; project to titles for the items.
        val titles: List<String> = if (query.isBlank()) {
            if (assistantId.isNullOrBlank()) return null
            conversationDao.getRecentConversationsOfAssistant(assistantId, 8)
                .filter { !me.rerere.rikkahub.data.lock.LockedChats.isLocked(it.id) }.map { it.title }
                .filterNot { me.rerere.rikkahub.service.AppOrigin.isHiddenFromDrawer(it) }
        } else {
            conversationDao.searchConversationsByTitle(query, assistantId)
                .filter { !me.rerere.rikkahub.data.lock.LockedChats.isLocked(it.id) }.map { it.title }
                .filterNot { me.rerere.rikkahub.service.AppOrigin.isHiddenFromDrawer(it) }.take(8)
        }

        val items = titles.asSequence()
            .filter { it.isNotBlank() }
            .mapIndexed { index, title ->
                ChatCompletionItem(
                    label = title,
                    insertText = "@[$title] ",
                    icon = HugeIcons.Message01,
                    sortScore = if (query.isBlank()) 8 - index else 800 - index,
                )
            }
            .toList()

        if (items.isEmpty()) return null
        return ChatCompletionList(providerId = id, replacementRange = mention.range, items = items)
    }
}
