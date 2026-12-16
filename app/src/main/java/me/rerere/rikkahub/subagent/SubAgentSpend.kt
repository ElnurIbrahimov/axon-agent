package me.rerere.rikkahub.subagent

import me.rerere.ai.ui.UIMessage

/**
 * Crew spend: a helper started from a crew chat (a room) counts in that chat's daily spend, and a
 * crew chat whose daily limit is used up starts no more helpers. A helper's turns run in its own
 * child chat, so the room's own spend never saw them. The room side
 * ([me.rerere.rikkahub.service.chat.ChatRoomOrchestrator]) sets [sink]; the engine books each run
 * once when it ends and asks before each dispatch.
 */
object SubAgentSpend {

    /** The dispatch error when the crew chat's daily limit is used up. */
    const val CREW_BUDGET_ERROR = "crew_budget"

    interface Sink {
        /** Adds [childMessages]' usage (the run's assistant messages) to [parentChatId]'s spend today; nothing for a chat that is not a crew chat. */
        suspend fun book(parentChatId: String, childMessages: List<UIMessage>)

        /** Why [parentChatId] may start no helper now (its daily limit is used up), or null. */
        suspend fun refusal(parentChatId: String): String?
    }

    @Volatile
    var sink: Sink? = null
}
