package me.rerere.rikkahub.data.ai.tools.local

import me.rerere.rikkahub.data.ai.tools.withEffectField
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext

fun toastTool(
    context: Context,
    invocationContext: ToolInvocationContext = ToolInvocationContext.EMPTY,
    streamer: InteractiveToolStreamer = InteractiveToolStreamer.NoOp,
): Tool = Tool(
    name = "show_toast",
    description = """
        Show a brief toast popup over whatever is currently on screen.
        Use sparingly — toasts are intrusive and only useful for short, momentary feedback.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("text", buildJsonObject {
                    put("type", "string")
                    put("description", "The text to display in the toast")
                })
                put("long", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Use long duration toast (default false)")
                })
            },
            required = listOf("text")
        )
    },
    execute = {
        wakeScreenIfNeeded(context)
        val params = it.jsonObject
        val text = params["text"]?.jsonPrimitive?.contentOrNull
            ?: error("text is required")
        val long = params["long"]?.jsonPrimitive?.booleanOrNull ?: false
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(
                context,
                text,
                if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT
            ).show()
        }
        // A toast has no observable residue, so DISPATCHED is the ceiling.
        // For a fire-and-forget tool the dispatch IS the intended outcome, so `success` stays true
        // and the ceiling rides in `effect` alone (withEffectField, not withEffect). Marking these
        // success=false would invite a retry of a toast that was already shown.
        val payload = buildJsonObject { put("success", true) }
            .withEffectField(me.rerere.rikkahub.data.ai.tools.ToolEffect.DISPATCHED)
        streamer.streamIfHeadless(invocationContext, "ShowToast: ${text.take(50)}")
        listOf(UIMessagePart.Text(payload.toString()))
    }
)
