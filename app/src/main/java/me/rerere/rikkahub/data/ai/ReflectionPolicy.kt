package me.rerere.rikkahub.data.ai

/**
 * SOTA round C - the reflection pass ("Plan -> Act -> Reflect", phase 1b).
 *
 * When the generation loop force-ends a turn (the tool-step budget ran out, or the loop
 * guard tripped repeatedly), ONE cheap fast-model call decides: give up, or try again
 * with a different approach? Guidance re-runs the turn once with a bounded budget
 * ([REFLECTION_MAX_EXTRA_STEPS]); give-up keeps today's honest stop (stopReason stays)
 * and explains why on the message.
 *
 * turn_budget is deliberately excluded: the wall-clock cap means the turn already
 * consumed its time budget, and granting more time would defeat the cap.
 *
 * Pure module: callers resolve the flags and pass resolved values.
 */
internal object ReflectionPolicy {
    const val MAX_USER_CHARS = 1500
    const val MAX_LAST_TEXT_CHARS = 1000
    const val MAX_REASON_CHARS = 200
    const val MAX_NOTE_CHARS = 600

    /** Step budget for the single retry run. */
    const val REFLECTION_MAX_EXTRA_STEPS = 12

    const val MAX_ERRORS = 3
    const val MAX_ERROR_CHARS = 200

    /**
     * Error codes that no second attempt can fix: something the owner has to switch on or
     * install first. A turn that ended on one gives up at once (no reflection call, no 12 more
     * steps of guessing) and says what is missing.
     */
    private val SETUP_MARKERS = listOf(
        "AccessibilityService not active", "accessibility_not_enabled", "notification_listener_not_bound",
        "termux_not_installed", "termux_permission", "termux_external_apps_off", "termux_background_start_blocked",
        "shizuku_not_running", "shizuku_permission", "permission_not_granted",
        "whisper_not_installed", "whisper_model_missing",
    )

    /** The first of [errors] that needs the owner to set something up, or null. */
    fun setupBlocker(errors: List<String>): String? =
        errors.firstOrNull { error -> SETUP_MARKERS.any { error.contains(it, ignoreCase = true) } }

    sealed interface Outcome {
        /** The model decided more attempts won't help; [reason] is shown to the user. */
        data class GiveUp(val reason: String) : Outcome

        /** Concrete corrective guidance for one more attempt. */
        data class Guidance(val note: String) : Outcome

        /** No usable reflection (call failure, empty, or unparseable output). */
        data object None : Outcome
    }

    fun shouldReflect(stopReason: String?, enabled: Boolean, depth: Int): Boolean {
        if (!enabled || depth != 0) return false
        // tool_errors joins the reflectable stops: a turn whose tools all failed
        // is exactly the turn a reflection note can steer around.
        return stopReason == "max_steps" || stopReason == "loop_guard" || stopReason == "tool_errors"
    }

    fun buildPrompt(
        userText: String,
        lastAssistantText: String,
        toolSummary: String,
        stopReason: String,
        recentErrors: List<String> = emptyList(),
    ): String {
        val user = userText.trim().let { if (it.length > MAX_USER_CHARS) it.take(MAX_USER_CHARS) else it }
        val last = lastAssistantText.trim().let { if (it.length > MAX_LAST_TEXT_CHARS) it.take(MAX_LAST_TEXT_CHARS) else it }
        return buildString {
            appendLine("You are a reflection assistant for an AI agent whose turn ended early.")
            appendLine("Stop reason: ${explain(stopReason)}")
            appendLine("Tools the agent used this turn: ${toolSummary.ifBlank { "none" }}")
            if (recentErrors.isNotEmpty()) {
                appendLine("Last tool errors:")
                recentErrors.takeLast(MAX_ERRORS).forEach { appendLine("- ${it.take(MAX_ERROR_CHARS)}") }
            }
            appendLine()
            appendLine("User request:")
            appendLine(user)
            appendLine()
            appendLine("Last assistant output (possibly truncated):")
            appendLine(last)
            appendLine()
            appendLine("Decide the best next move. Reply in EXACTLY one of these two formats, nothing else:")
            appendLine("GIVE_UP: <one sentence explaining why another attempt won't help>")
            appendLine("GUIDANCE: <2-4 sentences of concrete corrective guidance for one more attempt>")
        }
    }

    fun parse(raw: String): Outcome {
        val text = raw.trim()
            .lines()
            .filterNot { it.trim().startsWith("```") }
            .joinToString("\n")
            .trim()
        if (text.isEmpty()) return Outcome.None
        val giveUp = GIVE_UP.find(text)
        if (giveUp != null) {
            val reason = text.substring(giveUp.range.last + 1).trim()
                .lines().firstOrNull().orEmpty().trim()
            return Outcome.GiveUp(reason.take(MAX_REASON_CHARS))
        }
        val guidance = GUIDANCE.find(text)
        if (guidance != null) {
            val note = text.substring(guidance.range.last + 1).trim().take(MAX_NOTE_CHARS)
            return if (note.isBlank()) Outcome.None else Outcome.Guidance(note)
        }
        return Outcome.None
    }

    private fun explain(stopReason: String): String = when (stopReason) {
        "max_steps" -> "it reached the tool-step budget for the turn"
        "loop_guard" -> "the loop guard tripped repeatedly (similar tool calls kept repeating)"
        else -> "the turn was force-ended ($stopReason)"
    }

    private val GIVE_UP = Regex("^(?:\\*\\*)?GIVE[ _]?UP(?:\\*\\*)?\\s*:?\\s*", RegexOption.IGNORE_CASE)
    private val GUIDANCE = Regex("^(?:\\*\\*)?GUIDANCE(?:\\*\\*)?\\s*:?\\s*", RegexOption.IGNORE_CASE)
}
