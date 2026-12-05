package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart

/**
 * M7g - a reply that promises a reminder ("I'll remind you on Friday") without having set one.
 * The words alone did nothing: no job was scheduled, and the owner found out on Friday. English,
 * Azerbaijani and Russian.
 */
private val REMINDER_PROMISE = Regex(
    "\\b(i('| wi)ll|i can|let me) remind you\\b|\\bremind you (on|at|tomorrow|in|before|about)\\b|" +
        "xat\u0131rla[dt]a(ca\u011f[a\u0131]m|ram)|\u043d\u0430\u043f\u043e\u043c\u043d\u044e",
    RegexOption.IGNORE_CASE,
)

/** Tools that do set a reminder; one of them in the reply means the promise was kept. */
private val REMINDER_TOOLS = setOf("schedule_job", "set_alarm", "set_timer", "create_calendar_event", "commitments")

internal fun promisesReminderWithoutOne(message: UIMessage): Boolean {
    if (message.role != MessageRole.ASSISTANT) return false
    val text = message.parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
    if (!REMINDER_PROMISE.containsMatchIn(text)) return false
    // A call that answered an error (alarm_needs_app_open, no_clock_app…) or that he denied set nothing.
    return message.parts.filterIsInstance<UIMessagePart.Tool>().none { tool ->
        tool.toolName in REMINDER_TOOLS &&
            tool.approvalState !is me.rerere.ai.ui.ToolApprovalState.Denied &&
            !toolOutputIsError(tool.output)
    }
}
