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

        /**
         * Why [parentChatId] may start no helper now (its daily limit is used up, counting [inFlight],
         * what its helpers still working have spent so far), or null.
         */
        suspend fun refusal(parentChatId: String, inFlight: me.rerere.rikkahub.room.RoomSpend): String?
    }

    @Volatile
    var sink: Sink? = null

    /**
     * What the helpers [parentChatId] started and that still work have spent so far: their live
     * tally ([spendOf], by child chat id), the money of priced models and the tokens of unpriced
     * ones (as a room counts its members). A run is booked only when it ends, so the crew chat's
     * daily limit used to let a dispatch through while earlier helpers were still spending.
     */
    internal fun inFlightSpend(
        runs: List<SubAgentRun>,
        parentChatId: String,
        spendOf: (String) -> SubAgentBudget.Spend,
    ): me.rerere.rikkahub.room.RoomSpend {
        val spends = runs.filter { it.parentChatId == parentChatId }.mapNotNull { it.childConversationId }.distinct().map(spendOf)
        return me.rerere.rikkahub.room.RoomSpend(
            usd = spends.sumOf { it.usd },
            tokens = spends.sumOf { it.tokens },
            unpricedTokens = spends.filter { it.usd <= 0.0 }.sumOf { it.tokens },
        )
    }
}
