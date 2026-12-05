package me.rerere.rikkahub.data.ai.limits

import java.util.concurrent.ConcurrentHashMap
import me.rerere.rikkahub.data.preferences.TermuxDefaults

/**
 * App-wide @Volatile runtime holder for tool execution limits that span all tool families
 * (not just Termux). Currently holds the per-turn wall-clock budget that was previously
 * hardcoded in GenerationHandler.kt.
 *
 * Pushed from [me.rerere.rikkahub.data.preferences.TermuxPreferences.init] because the
 * Termux settings page is where the user configures it (per spec: "exposed on the Termux
 * page since that's where issue #5 raised it"). The field itself is app-wide and the
 * holder lives in data/ai/limits/ to reflect that.
 */
object ToolRuntimeLimits {
    @Volatile var turnBudgetMs: Long = TermuxDefaults.DEFAULT_TURN_BUDGET_MS

    /**
     * Tool-call iterations a single turn may run before it is force-ended. Was hardcoded at 32,
     * which truncated long Termux chains mid-task (issue #22).
     */
    @Volatile var maxToolSteps: Int = TermuxDefaults.DEFAULT_MAX_TOOL_STEPS

    /**
     * Per-conversation max-steps overrides. The sub-agent engine sets its run's declared
     * `max_trips` here for the lifetime of the child conversation so [GenerationLoop] honors
     * the declared cap instead of the app-global value; the engine clears it in its finally.
     */
    private val conversationMaxSteps = ConcurrentHashMap<String, Int>()

    fun setConversationMaxToolSteps(conversationId: String, steps: Int) {
        conversationMaxSteps[conversationId] = steps.coerceAtLeast(1)
    }

    fun clearConversationMaxToolSteps(conversationId: String) {
        conversationMaxSteps.remove(conversationId)
    }

    /** Effective per-turn tool-step cap for [conversationId], falling back to the global. */
    fun effectiveMaxToolSteps(conversationId: String?): Int =
        conversationId?.let { conversationMaxSteps[it] } ?: maxToolSteps
}
