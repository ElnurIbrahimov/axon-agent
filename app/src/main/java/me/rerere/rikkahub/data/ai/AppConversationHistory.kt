package me.rerere.rikkahub.data.ai

import kotlin.uuid.Uuid
import me.rerere.ai.agent.ports.ConversationHistory
import me.rerere.rikkahub.data.repository.ConversationRepository

/**
 * The app-side binding for [ConversationHistory].
 * Keeps the repository and prompt formatting in `:app`; `GenerationLoop` only sees the port.
 */
class AppConversationHistory(
    private val conversationRepo: ConversationRepository,
) : ConversationHistory {
    override suspend fun recentChatsPrompt(assistantId: Uuid): String =
        buildRecentChatsPrompt(assistantId, conversationRepo)
}
