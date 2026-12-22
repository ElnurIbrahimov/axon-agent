package me.rerere.rikkahub.data.ai

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.android.Logging
import me.rerere.rikkahub.data.ai.tools.DeviceLock
import me.rerere.rikkahub.data.ai.tools.SensitiveTargets

/*
 * Checks a step's screen calls get right before each one runs. The model planned every call in a
 * step against the screen it last read; by the time the second or third runs, the first may have
 * failed or moved the screen.
 */

/** What a screen call gets instead of running after an earlier screen call in its step failed. */
internal val SCREEN_STEP_SKIPPED: String = buildJsonObject {
    put("error", "skipped_screen_changed")
    put(
        "detail",
        "Not run: an earlier screen action in this step failed, so the screen is not the one this call " +
            "was planned for. Read the screen again, then act.",
    )
}.toString()

/**
 * Whether a screen call failed: an error envelope, `success: false`, or an observed `effect:
 * failed`. Calls that do not act on the screen never count.
 */
internal fun screenActionFailed(toolName: String, output: List<UIMessagePart>): Boolean {
    if (toolName !in DeviceLock.SCREEN_TOOLS) return false
    if (toolErrorMessage(output) != null) return true
    val first = output.filterIsInstance<UIMessagePart.Text>().firstOrNull()?.text ?: return false
    // An untrusted-content header line may sit in front of the envelope (ToolResultProvenance).
    val body = if (first.startsWith("[untrusted ")) first.substringAfter('\n', "") else first
    if (!body.trimStart().startsWith("{")) return false
    val envelope = try {
        Json.parseToJsonElement(body) as? JsonObject
    } catch (e: SerializationException) {
        Logging.log("ScreenStepChecks", "$toolName output is not JSON: ${e.message}")
        null
    } ?: return false
    return (envelope["success"] as? JsonPrimitive)?.contentOrNull == "false" ||
        (envelope["effect"] as? JsonPrimitive)?.contentOrNull == "failed"
}

/**
 * F8 - what a call presses, read again right before it runs, against what was known when it was
 * proposed or approved. An approved Send / Pay / Delete / ... must still be the same button in the
 * same app; a call that now lands on one (an earlier call typed the text that turned a mic button
 * into Send) is refused so it can be asked about. Null lets the call run.
 *
 * A press approved on a page that would not say what it is ([SensitiveTargets.NO_ANSWER_LABEL]) runs
 * when the page has since answered and it is nothing to ask about: his Allow covered more than that.
 */
internal fun sensitiveRecheckRefusal(approved: SensitiveTargets.Target?, now: SensitiveTargets.Target?): JsonObject? = when {
    approved?.label == SensitiveTargets.NO_ANSWER_LABEL && now == null -> null
    approved != null ->
        if (now == null || now.label != approved.label || now.packageName != approved.packageName) {
            buildJsonObject {
                put("error", "target_changed")
                put(
                    "detail",
                    "The owner approved pressing \"${approved.label}\", but that is no longer what this call " +
                        "would press. Read the screen again and ask again if needed.",
                )
            }
        } else {
            null
        }
    now != null -> buildJsonObject {
        put("error", "needs_approval_now")
        put(
            "detail",
            "The screen changed after this call was proposed: it would now press \"${now.label}\"" +
                (now.packageName?.let { " in $it" } ?: "") + ", which the owner must approve. It was not run. " +
                "Read the screen, then propose it again on its own.",
        )
    }
    else -> null
}
