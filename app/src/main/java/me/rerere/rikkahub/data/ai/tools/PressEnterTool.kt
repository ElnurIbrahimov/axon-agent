package me.rerere.rikkahub.data.ai.tools

import android.os.Build
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.local.AccessibilityServiceHandle
import me.rerere.rikkahub.service.RikkaAccessibilityService

/**
 * Enter in another app's text field: the focused field's own action key (Search, Go, Send, Done)
 * pressed through the Accessibility service, so it works with any keyboard on Android 11+. It is
 * the one key action left; typing goes through set_text.
 */

/** Names the model may give for Enter. Blank means Enter too (the only key this tool presses). */
private val ENTER_KEY_NAMES = setOf(
    "enter", "return", "keycode_enter", "numpad_enter", "66", "160",
    "search", "go", "send", "done", "ime_action",
)

/** True when [raw] asks for Enter (or names no key at all). */
internal fun isEnterKey(raw: String?): Boolean =
    raw.isNullOrBlank() || raw.trim().lowercase() in ENTER_KEY_NAMES

private fun errorEnvelope(error: String, detail: String, recovery: String): List<UIMessagePart> =
    listOf(UIMessagePart.Text(buildJsonObject {
        put("error", error)
        put("detail", detail)
        put("recovery", recovery)
    }.toString()))

private fun envelope(json: JsonObject): List<UIMessagePart> = listOf(UIMessagePart.Text(json.toString()))

fun pressEnterTool(): Tool = Tool(
    name = "keyboard_press_key",
    description = "Press Enter in the text field that is focused on the phone screen (another " +
        "app's search box, address bar or chat input): the field's own action key (Search, Go, " +
        "Send, Done). Works with any keyboard on Android 11+ through the Accessibility service. " +
        "Only Enter is supported; type text with set_text first. Password fields are refused. " +
        "Example: keyboard_press_key(key=\"enter\").",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("key", buildJsonObject {
                    put("type", "string")
                    put("description", "Always \"enter\" (the default). Any other key is refused.")
                })
            },
        )
    },
    needsApproval = { true },
    execute = { args ->
        val raw = (args as? JsonObject)?.get("key")?.jsonPrimitive?.contentOrNull
        if (!isEnterKey(raw)) {
            return@Tool errorEnvelope(
                "unsupported_key", "Only Enter can be pressed; '$raw' is not Enter.",
                "Call keyboard_press_key with key=\"enter\", or use set_text, tap or global_action.",
            )
        }
        val svc = RikkaAccessibilityService.instance
            ?: return@Tool envelope(AccessibilityServiceHandle.notActiveEnvelope())
        // The owner took the phone back (Pause on the pill): wait for Resume, as every screen action does.
        if (!me.rerere.rikkahub.data.ai.tools.local.AgentPause.awaitResumed()) {
            return@Tool errorEnvelope(
                "paused_by_owner", "The owner took over the phone and has not resumed.",
                "Stop acting on the screen; ask what to do next.",
            )
        }
        val focused = svc.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        val target = me.rerere.rikkahub.data.ai.tools.local.screenTargetAt(svc, null, focused?.windowId)
        ScreenTargetGuard.reasonFor(target)?.let { reason ->
            return@Tool envelope(ScreenTargetGuard.refusal(reason))
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return@Tool errorEnvelope(
                "needs_android_11", "Pressing Enter in another app needs Android 11 or newer.",
                "Tap the on-screen Enter or Search key with tap instead.",
            )
        }
        imeEnterOnFocused(focused) ?: errorEnvelope(
            "no_focused_field", "No editable text field is focused, or the focused field is a password field.",
            "Tap the text field first so it has focus, then press Enter again.",
        )
    },
)

/**
 * Presses the focused field's IME action. Null when it cannot be pressed this way: older Android,
 * no focused editable field, or a password field.
 */
internal fun imeEnterOnFocused(focused: AccessibilityNodeInfo?): List<UIMessagePart>? {
    val field = focused?.takeIf { it.isEditable && !it.isPassword } ?: return null
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        val done = field.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        return listOf(UIMessagePart.Text(buildJsonObject {
            put("ok", done)
            put("key_code", KeyEvent.KEYCODE_ENTER)
            put("via", "accessibility_ime_enter")
        }.withEffect(if (done) ToolEffect.DISPATCHED else ToolEffect.FAILED).toString()))
    }
    return null
}
