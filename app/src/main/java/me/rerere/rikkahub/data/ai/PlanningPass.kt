package me.rerere.rikkahub.data.ai

/**
 * SOTA round C - the planning pass ("Plan -> Act -> Reflect", phase 1a).
 *
 * Before the first model request of a task-shaped interactive turn, a cheap fast-model
 * call drafts a short execution plan. The plan text rides the volatile context tail
 * (see [injectVolatileTail] in GenerationLoop.kt) so the stable prompt prefix stays
 * byte-identical and provider prefix caching is not broken. The steps are also attached
 * to the final assistant message as [me.rerere.ai.ui.UIMessageAnnotation.Plan] for the
 * chat UI.
 *
 * Discipline:
 * - Pure module: no Android, no provider, no settings dependencies. Callers pass the
 *   resolved flags so this is fully unit-testable.
 * - Planning must NEVER break a turn: callers wrap the model call in runCatching and
 *   fall back to plan-less generation on any failure.
 */
internal object PlanningPass {
    /** Below this space-word count a message is treated as conversational, not task-shaped. */
    const val MIN_SPACE_WORDS = 12

    /** CJK text has no spaces; task-shape is approximated by character count instead. */
    const val MIN_CJK_CHARS = 24

    const val MAX_STEPS = 6
    const val MAX_STEP_CHARS = 160
    const val MAX_USER_CHARS = 2000
    const val MAX_TOOL_NAMES = 40

    /** Sentinel the planner model replies with when no plan is needed. */
    const val NO_PLAN = "NO_PLAN"

    /**
     * Gate for the planning call. [isReasoning] = the active model already reasons
     * natively (ModelAbility.REASONING); [enabled] = the user setting; [isHeadless] =
     * cron / sub-agent / external-automation runs where planning only costs money.
     */
    fun shouldPlan(
        text: String,
        isReasoning: Boolean,
        enabled: Boolean,
        isHeadless: Boolean,
    ): Boolean {
        if (!enabled || isHeadless || isReasoning) return false
        return isTaskShaped(text)
    }

    /**
     * Task-shaped = long enough to plausibly need several steps. Space-delimited words
     * for latin scripts, raw character count for CJK/Hangul (no spaces to count).
     */
    fun isTaskShaped(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        val spaceWords = trimmed.split(Regex("\\s+")).count { it.isNotBlank() }
        if (spaceWords >= MIN_SPACE_WORDS) return true
        val cjkChars = trimmed.count { ch ->
            val c = ch.code
            c in 0x4E00..0x9FFF || // CJK Unified Ideographs
                c in 0x3040..0x30FF || // Hiragana + Katakana
                c in 0xAC00..0xD7AF // Hangul syllables
        }
        return cjkChars >= MIN_CJK_CHARS
    }

    /**
     * SOTA plan 6.3 - re-plan context: a reflection retry's planning call is told why the
     * previous attempt stopped early, so the revised plan can route around it. Pure.
     */
    /**
     * Planning input resolution. A fresh user tail plans as-is; a reflection
     * RETRY tails on the FAILED ASSISTANT turn, so the planning pass (carrying the replan
     * note) used to never run there - the note must fall back to the last user message.
     * Assistant tails without a note never plan.
     */
    fun planningInput(
        lastRealIsUser: Boolean,
        lastRealText: String?,
        lastUserText: String?,
        replanNote: String?,
    ): String? = when {
        lastRealIsUser -> lastRealText?.trim()?.ifBlank { null }
        replanNote != null -> lastUserText?.trim()?.ifBlank { null }
        else -> null
    }

    fun replanUserText(original: String, note: String?): String {
        if (note.isNullOrBlank()) return original
        return original + "\n\n[Previous attempt stopped early: " + note.trim().take(300) +
            "]\nAdjust the plan so it avoids that outcome."
    }

    fun buildPrompt(userText: String, toolNames: List<String>): String {
        val tools = toolNames
            .take(MAX_TOOL_NAMES)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        val text = userText.trim().let { if (it.length > MAX_USER_CHARS) it.take(MAX_USER_CHARS) else it }
        return buildString {
            appendLine("You are a planning assistant for an AI agent.")
            appendLine("Draft a short execution plan for the user's request using the available tools when needed.")
            appendLine("Rules:")
            appendLine("- 2 to $MAX_STEPS steps, one line each, imperative mood.")
            appendLine("- No preamble, no markdown fences, no commentary.")
            appendLine("- If the request needs no tools and can be answered directly, reply exactly: $NO_PLAN")
            if (tools.isNotEmpty()) {
                appendLine("Available tools: ${tools.joinToString(", ")}")
            }
            appendLine()
            appendLine("User request:")
            append(text)
        }
    }

    private val STEP_MARKER = Regex("^(?:\\d{1,2}\\s*[.)\\]:、]|[-*•])\\s*")
    private val NO_PLAN_LEAD = charArrayOf('*', '_', '`', '"', '\'', '.', ' ', '\t')

    /**
     * Parse the planner model's raw reply. Returns null when there is no usable plan
     * (NO_PLAN sentinel, empty, or garbage) - callers then simply skip the injection.
     */
    fun parsePlan(raw: String): List<String>? {
        val contentLines = raw.trim()
            .lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .filterNot { it.startsWith("```") }
        if (contentLines.isEmpty()) return null
        if (contentLines.first().trimStart(*NO_PLAN_LEAD).uppercase().startsWith(NO_PLAN)) return null

        val steps = ArrayList<String>()
        for (line in contentLines) {
            val body = stripMarker(line)
            if (body == null) {
                // No enumeration marker: a lone trailing-colon header ("Plan:") is dropped,
                // anything else is treated as a step line (the model answered in prose lines).
                if (line.endsWith(":")) continue
                steps += line
            } else if (body.isNotEmpty()) {
                steps += body
            }
            if (steps.size >= MAX_STEPS) break
        }

        val cleaned = steps
            .map { if (it.length > MAX_STEP_CHARS) it.take(MAX_STEP_CHARS).trimEnd() else it }
            .filter { it.length >= 2 }
        return cleaned.ifEmpty { null }
    }

    /** Returns the text after a leading "1." / "2)" / "-" / "•" marker, or null when absent. */
    private fun stripMarker(line: String): String? {
        val match = STEP_MARKER.find(line) ?: return null
        return line.substring(match.range.last + 1).trim()
    }
}
