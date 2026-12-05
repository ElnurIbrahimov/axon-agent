package me.rerere.rikkahub.data.ai.tools.local

import me.rerere.rikkahub.data.ai.tools.withEffect
import android.app.NotificationManager
import android.content.Context
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext

private val DND_FILTERS: Map<String, Int> = mapOf(
    "all" to NotificationManager.INTERRUPTION_FILTER_ALL,
    "priority" to NotificationManager.INTERRUPTION_FILTER_PRIORITY,
    "alarms" to NotificationManager.INTERRUPTION_FILTER_ALARMS,
    "none" to NotificationManager.INTERRUPTION_FILTER_NONE,
)

private fun filterName(filter: Int): String = when (filter) {
    NotificationManager.INTERRUPTION_FILTER_ALL -> "all"
    NotificationManager.INTERRUPTION_FILTER_PRIORITY -> "priority"
    NotificationManager.INTERRUPTION_FILTER_ALARMS -> "alarms"
    NotificationManager.INTERRUPTION_FILTER_NONE -> "none"
    else -> "unknown"
}

/**
 * improvement I5.4 - Do Not Disturb control. Mode semantics mirror the system UI:
 * all = DND off, priority = priority interruptions only, alarms = alarms only,
 * none = total silence. Every transition needs the same notification-policy access as
 * the ringer's silent/vibrate modes; the reply reports previous and new state.
 */
fun setDndTool(
    context: Context,
    invocationContext: ToolInvocationContext = ToolInvocationContext.EMPTY,
    streamer: InteractiveToolStreamer = InteractiveToolStreamer.NoOp,
): Tool = Tool(
    name = "set_dnd",
    description = """
        Set Do Not Disturb: all (DND off), priority (priority interruptions only),
        alarms (alarms only) or none (total silence). Requires notification-policy
        access; the reply reports the previous and new state. Use for explicit requests
        like "turn on do not disturb".
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("mode", buildJsonObject {
                    put("type", "string")
                    put("description", "Target filter: all (off), priority, alarms or none (total silence)")
                })
            },
            required = listOf("mode")
        )
    },
    execute = {
        wakeScreenIfNeeded(context)
        val params = it.jsonObject
        val modeName = params["mode"]?.jsonPrimitive?.contentOrNull?.lowercase()
            ?: error("mode is required")
        val filter = DND_FILTERS[modeName]
        if (filter == null) {
            return@Tool listOf(
                UIMessagePart.Text(
                    buildJsonObject {
                        put("error", "unknown mode: $modeName (use all, priority, alarms or none)")
                    }.toString()
                )
            )
        }
        val nm = context.getSystemService(NotificationManager::class.java)
            ?: return@Tool listOf(
                UIMessagePart.Text(
                    buildJsonObject { put("error", "NotificationManager unavailable") }.toString()
                )
            )
        if (!PermissionHelper.hasDndAccess(context)) {
            return@Tool listOf(
                UIMessagePart.Text(
                    buildJsonObject {
                        put("error", "DND access not granted; cannot set do-not-disturb to $modeName")
                        put("hint", "Grant notification-policy access in Settings, then retry")
                    }.toString()
                )
            )
        }
        val previous = runCatching { nm.currentInterruptionFilter }.onFailure { me.rerere.rikkahub.data.ai.tools.logReadbackFailure(it) }.getOrNull()
        val payload = try {
            nm.setInterruptionFilter(filter)
            // Read the filter back: the platform accepts calls it then
            // ignores (no policy access, or an OEM quirk), and the old code called that success.
            val applied = runCatching { nm.currentInterruptionFilter }.onFailure { me.rerere.rikkahub.data.ai.tools.logReadbackFailure(it) }.getOrNull()
            buildJsonObject {
                put("mode", modeName)
                if (previous != null) put("previous", filterName(previous))
                if (applied != null) put("applied", filterName(applied))
            }.withEffect(me.rerere.rikkahub.data.ai.tools.readbackEffect(applied, filter))
        } catch (_: SecurityException) {
            buildJsonObject { put("error", "DND access not granted; cannot set do-not-disturb to $modeName") }
                .withEffect(me.rerere.rikkahub.data.ai.tools.ToolEffect.UNKNOWN)
        }
        streamer.streamIfHeadless(invocationContext, "DND -> $modeName")
        listOf(UIMessagePart.Text(payload.toString()))
    }
)
