package me.rerere.rikkahub.data.files

import kotlinx.coroutines.flow.first
import me.rerere.rikkahub.data.chat.ChatDraftStore
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.collectFileNames
import me.rerere.rikkahub.service.QueuedInputStore
import me.rerere.rikkahub.utils.JsonInstant

/**
 * Every chat-folder file name something still points at: a chat (live or in the bin) or its
 * wallpaper, the settings (avatars, backgrounds, teammate photos), a composer draft, or a message
 * kept queued across a restart. Files → Clean keeps these, and the web companion's delete of a
 * draft attachment treats them as in use: one definition for both. Throws when the settings have
 * not loaded (an unreadable "in use" must not read as "unused").
 */
suspend fun filesInUse(
    conversationRepo: ConversationRepository,
    settingsStore: SettingsStore,
    draftStore: ChatDraftStore,
    queuedInputStore: QueuedInputStore,
): Set<String> {
    // Avatars, backgrounds, teammate photos and his own avatar live in the settings.
    val settings = settingsStore.settingsFlowRaw.first()
    check(!settings.init) { "settings not readable" }
    val inUse = HashSet(conversationRepo.referencedFileNames())
    collectFileNames(JsonInstant.encodeToString(settings), inUse)
    draftStore.allDraftParts().forEach { collectFileNames(it, inUse) }
    // A message queued before the app closed comes back on the next open, with its attachment.
    queuedInputStore.allParts().forEach { collectFileNames(it, inUse) }
    return inUse
}
