package me.rerere.rikkahub.ui.pages.chat

import androidx.annotation.StringRes
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.model.Conversation

/** The sidebar's chat sections, in list order. Pinned shows only while a chat is pinned. */
enum class ChatSection { Pinned, Recents }

/** Which section a chat sits in. The list is sorted pinned first, then newest first. */
internal fun chatSectionOf(conversation: Conversation): ChatSection =
    if (conversation.isPinned) ChatSection.Pinned else ChatSection.Recents

/** The header that goes before [after], or null when [before] sits in the same section. */
internal fun sectionSeparator(
    before: ConversationListItem.Item?,
    after: ConversationListItem.Item?,
): ConversationListItem.SectionHeader? {
    if (after == null) return null
    val afterSection = chatSectionOf(after.conversation)
    val beforeSection = before?.let { chatSectionOf(it.conversation) }
    return if (afterSection != beforeSection) ConversationListItem.SectionHeader(afterSection) else null
}

@StringRes
internal fun ChatSection.labelRes(): Int = when (this) {
    ChatSection.Pinned -> R.string.pinned_chats
    ChatSection.Recents -> R.string.chat_group_recents
}
