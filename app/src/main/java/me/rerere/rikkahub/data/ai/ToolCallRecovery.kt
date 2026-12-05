package me.rerere.rikkahub.data.ai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * What the model is told when a call is refused before it runs: the loop guard, or arguments
 * that are not valid JSON. Pure, so the wording is testable without the loop.
 */

/** The loop guard's recovery line: the generic rule plus one tip that fits the tool's family. */
internal fun loopGuardRecovery(toolName: String, priorOccurrences: Int): String =
    "You have already called $toolName with identical arguments $priorOccurrences time(s) this turn " +
        "without progress. Stop retrying it. Change the arguments meaningfully, switch to a different " +
        "tool, or answer with what you have. " + loopGuardTip(toolName)

private val SCREEN_TOOLS = setOf(
    "tap", "long_press", "swipe", "scroll", "click_node", "find_node", "set_text", "read_window_tree",
    "global_action", "take_screenshot", "wake_screen", "launch_app",
)

private fun loopGuardTip(toolName: String): String = when {
    toolName in SCREEN_TOOLS ->
        "The screen did not change the way you expected: read it once, then pick a different selector " +
            "(text, content description, view id) or target. For a web search use " +
            "open_url(\"https://www.google.com/search?q=…\") instead of typing into a browser."
    toolName.startsWith("browser_") ->
        "Read the page once and choose a different element or selector, or open the target URL directly."
    toolName.startsWith("termux_") || toolName.startsWith("ssh_") || toolName.startsWith("workspace_") ||
        toolName == "shizuku_exec" || toolName.startsWith("exec_job") ->
        "Read the last command's stderr and exit code and fix the cause instead of re-running it."
    toolName.startsWith("memory") || toolName == "conversation_search" || toolName == "recent_chats" ->
        "Search with different words, or answer from what you already found."
    toolName.startsWith("web_") || toolName == "scrape_web" || toolName == "search_web" || toolName == "deep_research" ->
        "Try a different URL or query, or answer from what you already fetched."
    else -> "If the result is not what you need, say so and ask the user."
}

/**
 * A best-effort repair of tool arguments a model wrote as almost-JSON: trailing commas and
 * single-quoted strings (only when the text has no double quotes at all). Returns the repaired
 * text only when it parses as a JSON object, else null. Text that ends inside a string or with
 * brackets still open was cut off, not mis-written: closing it would run a different call
 * (a write without its `append`, half a delete list), so it is never "repaired".
 */
internal fun repairToolArgsJson(raw: String): String? {
    var text = raw.trim().ifEmpty { return "{}" }
    if ('"' !in text && '\'' in text) text = text.replace('\'', '"')
    val out = StringBuilder()
    val stack = ArrayDeque<Char>()
    var inString = false
    var escaped = false
    for (c in text) {
        if (inString) {
            out.append(c)
            when {
                escaped -> escaped = false
                c == '\\' -> escaped = true
                c == '"' -> inString = false
            }
            continue
        }
        when (c) {
            '"' -> { inString = true; out.append(c) }
            '{' -> { stack.addLast('}'); out.append(c) }
            '[' -> { stack.addLast(']'); out.append(c) }
            '}', ']' -> {
                trimTrailingComma(out)
                if (stack.lastOrNull() == c) stack.removeLast()
                out.append(c)
            }
            else -> out.append(c)
        }
    }
    if (inString || stack.isNotEmpty()) return null
    trimTrailingComma(out)
    val repaired = out.toString()
    if (repaired == raw.trim()) return null
    return repaired.takeIf { parsesAsJson(it, objectOnly = true) }
}

/** Whether [text] is valid JSON (a JSON object when [objectOnly]). Almost-JSON failing is expected here. */
private fun parsesAsJson(text: String, objectOnly: Boolean = false): Boolean = try {
    val element = Json.parseToJsonElement(text)
    !objectOnly || element is JsonObject
} catch (_: kotlinx.serialization.SerializationException) {
    false
} catch (_: IllegalArgumentException) {
    false
}

private fun trimTrailingComma(out: StringBuilder) {
    var i = out.length - 1
    while (i >= 0 && out[i].isWhitespace()) i--
    if (i >= 0 && out[i] == ',') out.deleteCharAt(i)
}

/**
 * Whether unparseable arguments look cut off (ending inside a string or with brackets left
 * open) rather than mis-written. Only a cut-off call should be told to split itself up.
 */
internal fun toolArgsLookCutOff(raw: String): Boolean {
    var depth = 0
    var inString = false
    var escaped = false
    for (c in raw) {
        if (inString) {
            when {
                escaped -> escaped = false
                c == '\\' -> escaped = true
                c == '"' -> inString = false
            }
            continue
        }
        when (c) {
            '"' -> inString = true
            '{', '[' -> depth++
            '}', ']' -> depth--
        }
    }
    return inString || depth > 0
}

/**
 * [tool] with its arguments repaired when they do not parse but [repairToolArgsJson] can fix
 * them; otherwise [tool] unchanged. Applied once, when the call is proposed, so every later
 * check and the execution read the same text.
 */
internal fun withRepairedInput(tool: me.rerere.ai.ui.UIMessagePart.Tool): me.rerere.ai.ui.UIMessagePart.Tool {
    if (tool.approvalState !is me.rerere.ai.ui.ToolApprovalState.Auto || tool.input.isBlank()) return tool
    if (parsesAsJson(tool.input)) return tool
    val repaired = repairToolArgsJson(tool.input) ?: return tool
    return tool.copy(input = repaired)
}

/** The recovery line for arguments that could not be parsed or repaired. */
internal fun invalidToolArgsRecovery(raw: String): String = if (toolArgsLookCutOff(raw)) {
    "The tool arguments were cut off before they were complete (the reply hit its token limit or the " +
        "stream dropped). Retry with a shorter call; split long content across several smaller calls."
} else {
    "The tool arguments are not valid JSON. Send one JSON object with double-quoted keys and strings, " +
        "no trailing commas and no comments."
}
