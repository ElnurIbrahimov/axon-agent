package me.rerere.rikkahub.data.ai

import me.rerere.ai.agent.ports.AgentLogSink
import me.rerere.ai.logging.AILogging

/**
 * The app-side binding for [AgentLogSink]. The ring, the
 * log level and the developer page stay in `:app`.
 */
class AppAgentLogSink(
    private val manager: AILoggingManager,
) : AgentLogSink {
    override fun log(entry: AILogging.Generation) = manager.addLog(entry)
}
