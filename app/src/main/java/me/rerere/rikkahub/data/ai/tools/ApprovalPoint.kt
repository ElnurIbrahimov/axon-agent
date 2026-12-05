package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart

/**
 * U2 - where a screen call that asks will land, read off the live screen when it asked: the
 * control's words, the app in front, and the point in screen pixels with a ring size. Kept on the
 * pending call, so the card, the notification and Telegram can say "Tap “Send” in WhatsApp".
 */
data class ApprovalPoint(
    val label: String?,
    val packageName: String?,
    val x: Int,
    val y: Int,
    val radius: Int,
) {
    fun toJson(): JsonObject = buildJsonObject {
        label?.let { put("label", it) }
        packageName?.let { put("package", it) }
        put("x", x)
        put("y", y)
        put("r", radius)
    }

    companion object {
        const val METADATA_KEY = "approval_target"
        const val DEFAULT_RADIUS = 56

        fun of(tool: UIMessagePart.Tool): ApprovalPoint? {
            val json = tool.metadata?.get(METADATA_KEY) as? JsonObject ?: return null
            fun text(key: String) = (json[key] as? JsonPrimitive)?.contentOrNull
            fun number(key: String) = (json[key] as? JsonPrimitive)?.intOrNull
            return ApprovalPoint(
                label = text("label"),
                packageName = text("package"),
                x = number("x") ?: return null,
                y = number("y") ?: return null,
                radius = number("r") ?: DEFAULT_RADIUS,
            )
        }
    }
}
