package me.rerere.rikkahub.data.ai.mcp.telemetry

import kotlinx.serialization.json.JsonObject
import me.rerere.rikkahub.data.ai.mcp.McpStatus
import me.rerere.rikkahub.utils.SecretRedaction
import kotlin.uuid.Uuid

/**
 * Builds the redacted, length-capped argument preview stored with each call record.
 * Pure; never throws on reasonable input (callers still wrap defensively).
 */
internal object McpCallRecorder {
    internal const val DIGEST_MAX = 200

    fun digest(args: JsonObject): String {
        val redacted = SecretRedaction.redact(args).toString()
        return if (redacted.length <= DIGEST_MAX) redacted else redacted.take(DIGEST_MAX) + "..."
    }
}

/**
 * Pure diffing of consecutive [McpStatus] map snapshots into lifecycle events for telemetry.
 * A state only produces an event when it is genuinely new - Connected after Connected, the
 * same Error message twice, or the same reconnect attempt twice are all suppressed. This is
 * what lets the manager side observe transitions without touching the connection state
 * machine itself.
 */
internal object McpStatusTransitions {
    sealed interface Event {
        val serverId: Uuid
        val name: String

        data class Connected(override val serverId: Uuid, override val name: String) : Event
        data class Errored(override val serverId: Uuid, override val name: String, val message: String) : Event
        data class Reconnecting(override val serverId: Uuid, override val name: String) : Event
    }

    fun diff(
        previous: Map<Uuid, McpStatus>,
        current: Map<Uuid, McpStatus>,
        names: Map<Uuid, String>,
    ): List<Event> {
        val events = mutableListOf<Event>()
        for ((id, now) in current) {
            val prev = previous[id]
            val name = names[id].orEmpty()
            when {
                now is McpStatus.Connected && prev !is McpStatus.Connected ->
                    events += Event.Connected(id, name)

                now is McpStatus.Reconnecting &&
                    (prev !is McpStatus.Reconnecting || prev.attempt != now.attempt) ->
                    events += Event.Reconnecting(id, name)

                now is McpStatus.Error &&
                    (prev !is McpStatus.Error || prev.message != now.message) ->
                    events += Event.Errored(id, name, now.message)
            }
        }
        return events
    }
}
