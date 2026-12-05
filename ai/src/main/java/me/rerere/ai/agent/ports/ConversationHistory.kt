package me.rerere.ai.agent.ports

import kotlin.uuid.Uuid

/**
 * The generation loop's view of conversation history.
 *
 * The loop only needs the "Recent Chats" prompt block for one assistant; it should not know
 * `ConversationRepository` or the Room entities. `:app` binds this to the existing
 * repository + formatter, tests can supply a fake, and the future `:agent` module keeps the
 * loop free of the data layer.
 */
interface ConversationHistory {
    /**
     * The recent-chats prompt block for [assistantId], or an empty string when the assistant
     * has no recent conversations (or the feature is disabled by the caller).
     */
    suspend fun recentChatsPrompt(assistantId: Uuid): String
}
