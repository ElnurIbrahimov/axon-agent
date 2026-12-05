package me.rerere.ai.agent.ports

import me.rerere.ai.logging.AILogging

/**
 * The generation loop's developer-log sink.
 *
 * [AILogging.Generation] is a redacted summary (no request object, no credentials) that now
 * lives in `:ai`; this port lets the loop emit it while `:app` keeps the in-memory ring, the
 * log level and the developer page.
 */
interface AgentLogSink {
    fun log(entry: AILogging.Generation)
}
