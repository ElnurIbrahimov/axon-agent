package me.rerere.rikkahub.data.ai.tools.local

import me.rerere.rikkahub.data.ai.tools.withEffect
import android.content.Context
import android.media.AudioManager
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext

private val RINGER_MODES: Map<String, Int> = mapOf(
    "silent" to AudioManager.RINGER_MODE_SILENT,
    "vibrate" to AudioManager.RINGER_MODE_VIBRATE,
    "normal" to AudioManager.RINGER_MODE_NORMAL,
)

/**
 * improvement I5.3 - full ringer control (silent / vibrate / normal). Reads already exist
 * (AudioInfoTool reports the current mode); until now the assistant could not CHANGE it.
 * Silent and vibrate are policy changes (API 23+): they require notification-policy (DND)
 * access, the same gate set_volume applies to the ring stream; normal never needs it.
 */
fun setRingerModeTool(
    context: Context,
    invocationContext: ToolInvocationContext = ToolInvocationContext.EMPTY,
    streamer: InteractiveToolStreamer = InteractiveToolStreamer.NoOp,
): Tool = Tool(
    name = "set_ringer_mode",
    description = """
        Switch the phone's ringer between normal, vibrate and silent. Silent/vibrate need
        notification-policy (DND) access; without it the call explains what to grant
        instead of guessing. Use for explicit requests like "silence my phone".
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("mode", buildJsonObject {
                    put("type", "string")
                    put("description", "Target ringer mode: normal, vibrate or silent")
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
        val mode = RINGER_MODES[modeName]
        if (mode == null) {
            return@Tool listOf(
                UIMessagePart.Text(
                    buildJsonObject {
                        put("error", "unknown mode: $modeName (use normal, vibrate or silent)")
                    }.toString()
                )
            )
        }
        val am = context.getSystemService(AudioManager::class.java)
            ?: return@Tool listOf(
                UIMessagePart.Text(
                    buildJsonObject { put("error", "AudioManager unavailable") }.toString()
                )
            )
        // Normal is always allowed; silent/vibrate are policy changes (DND access).
        if (mode != AudioManager.RINGER_MODE_NORMAL && !PermissionHelper.hasDndAccess(context)) {
            return@Tool listOf(
                UIMessagePart.Text(
                    buildJsonObject {
                        put("error", "DND access not granted; cannot switch to $modeName")
                        put("hint", "Grant notification-policy access in Settings, then retry")
                    }.toString()
                )
            )
        }
        val payload = try {
            am.ringerMode = mode
            // Verify by reading the mode back; a policy-restricted device
            // can accept the write and keep the old mode.
            val applied = am.ringerMode
            buildJsonObject {
                put("mode", modeName)
                put("applied", applied == mode)
            }.withEffect(me.rerere.rikkahub.data.ai.tools.readbackEffect(applied, mode))
        } catch (_: SecurityException) {
            buildJsonObject { put("error", "DND access not granted; cannot switch to $modeName") }
                .withEffect(me.rerere.rikkahub.data.ai.tools.ToolEffect.UNKNOWN)
        }
        streamer.streamIfHeadless(invocationContext, "Ringer -> $modeName")
        listOf(UIMessagePart.Text(payload.toString()))
    }
)
