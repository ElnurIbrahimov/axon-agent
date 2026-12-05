package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Typing or tapping into the Termux app runs commands past the Termux approval card: the card
 * for a tap or a keystroke never shows the command it amounts to. The Termux tools show it, so
 * screen and keyboard actions on Termux are refused and the model is pointed at them.
 */
object TermuxScreenGuard {
    const val ERROR = "termux_screen_refused"
    const val DETAIL = "Termux is on screen. Typing or tapping into it would run commands that the approval card never shows."
    const val RECOVERY = "Use termux_run_command, or termux_session_start / termux_session_send for an interactive " +
        "shell. Their approval shows the exact command."

    fun isTermux(packageName: String?): Boolean =
        packageName != null && (packageName == "com.termux" || packageName.startsWith("com.termux."))

    fun refusal(): JsonObject = buildJsonObject {
        put("error", ERROR)
        put("detail", DETAIL)
        put("recovery", RECOVERY)
    }
}
