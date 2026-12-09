package me.rerere.rikkahub.data.ai

import android.content.Context
import me.rerere.ai.agent.ports.AgentStrings
import me.rerere.rikkahub.R

/**
 * The app-side binding for the [AgentStrings] port.
 * Keeping the resource lookups here lets `GenerationLoop` drop its `R` dependency.
 */
class AppAgentStrings(private val context: Context) : AgentStrings {
    override fun retrying(retryNumber: Long, maxRetries: Int, failureReason: String): String =
        context.getString(R.string.chat_page_retrying, retryNumber, maxRetries, failureReason)

    override val planning: String
        get() = context.getString(R.string.chat_page_planning)

    override val readingChat: String
        get() = context.getString(R.string.chat_page_reading_chat)
}
