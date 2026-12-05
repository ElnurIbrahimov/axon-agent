package me.rerere.rikkahub.service.chat

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.utils.SecretRedaction

/*
 * E6 - a second look at a reply that did things: the fast model reads what was asked, what was
 * done (each call with how well its result is known) and what the reply says, and answers NONE or
 * one or two sentences that set the record straight. It runs after the reply is shown, so the
 * answer is never slower; with tools off, it can only correct the words, never act.
 */

/** Marks the "Check:" text a task check adds under a reply. */
const val TASK_CHECK_KEY = "task_check"
val TASK_CHECK_METADATA: JsonObject = buildJsonObject { put(TASK_CHECK_KEY, true) }

/** Steps from which a reply is worth a second look even when nothing reports an effect. */
internal const val TASK_CHECK_MIN_STEPS = 4

/**
 * The checker's prompt for [reply] to [request], or null when the reply does not qualify: no call
 * reported an effect (so nothing was done to the phone or elsewhere) and it took fewer than
 * [TASK_CHECK_MIN_STEPS] steps, or it was checked already.
 */
internal fun taskCheckPrompt(request: String, reply: UIMessage): String? {
    if (reply.parts.any { (it as? UIMessagePart.Text)?.metadata?.get(TASK_CHECK_KEY) != null }) return null
    val calls = reply.parts.filterIsInstance<UIMessagePart.Tool>().filter { it.isExecuted }
    val lines = calls.map { call -> actionLine(call) }
    val acted = lines.any { it.second != null }
    if (!acted && reply.stepUsages.size < TASK_CHECK_MIN_STEPS) return null
    val answer = reply.parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }.trim()
    if (answer.isBlank()) return null
    return buildString {
        appendLine("You check an assistant's report against what it actually did for the user.")
        appendLine()
        appendLine("The user asked:")
        appendLine(request.trim().take(REQUEST_CHARS))
        appendLine()
        appendLine("What the assistant did, in order (verified = read back and matches; dispatched or unknown = sent but not confirmed; failed = did not take effect):")
        lines.take(MAX_ACTIONS).forEach { (line, _) -> appendLine(line) }
        if (lines.size > MAX_ACTIONS) appendLine("- ... and ${lines.size - MAX_ACTIONS} more")
        appendLine()
        appendLine("The assistant answered:")
        appendLine(answer.take(ANSWER_CHARS))
        appendLine()
        appendLine("If the answer matches what was done and covers what was asked, reply with exactly NONE.")
        append(
            "Otherwise reply with one or two short sentences, addressed to the user, that set the record straight: " +
                "what the answer says was done that the actions do not back (failed, never attempted, or only " +
                "dispatched), or what was asked and not done. Name each failed step plainly: what it was for and its " +
                "error or exit code (\"The backup command failed (exit 1), so nothing was copied.\"). " +
                "Do not repeat what is right. Do not suggest next steps.",
        )
    }
}

/** The checker's words to show, or null when it found nothing ("NONE", empty). */
internal fun taskCheckFinding(raw: String): String? {
    val text = raw.trim().trim('"', '\'', '`').trim()
    if (text.isEmpty() || text.uppercase().startsWith("NONE")) return null
    val flat = text.replace(WHITESPACE, " ")
    return if (flat.length <= FINDING_CHARS) flat else flat.take(FINDING_CHARS - 1).trimEnd() + "…"
}

/** "- tap {"x":540,"y":1200} -> verified" and the effect, null when the call reported none. */
private fun actionLine(call: UIMessagePart.Tool): Pair<String, String?> {
    // A shell or file result opens with its provenance header ("[untrusted shell content from
    // ...]"): read with it, the envelope never parsed and a failed command looked done.
    val first = call.output.filterIsInstance<UIMessagePart.Text>().firstOrNull()?.text?.trim()
    val header = me.rerere.rikkahub.data.ai.tools.ToolResultProvenance.headerFor(call.toolName)
    val body = if (header != null && first != null && first.startsWith(header)) first.removePrefix(header).trim() else first
    val envelope = body?.let(::jsonObjectOrNull)
    val effect = (envelope?.get("effect") as? JsonPrimitive)?.contentOrNull
    val error = (envelope?.get("error") as? JsonPrimitive)?.contentOrNull
    // A command's own exit code, so the note can say which step failed and how.
    val exit = ((envelope?.get("exit_code") ?: envelope?.get("exitCode")) as? JsonPrimitive)?.intOrNull?.takeIf { it != 0 }
    val args = jsonObjectOrNull(call.input.trim())?.let { SecretRedaction.redact(it).toString() } ?: call.input.trim()
    val outcome = listOfNotNull(effect, exit?.let { "exit $it" }, error?.let { "error: " + it.take(ERROR_CHARS) })
        .joinToString("; ").ifEmpty { "done" }
    return "- ${call.toolName} ${args.take(ARGS_CHARS)} -> $outcome" to effect
}

private fun jsonObjectOrNull(text: String): JsonObject? {
    if (!text.startsWith("{")) return null
    return try {
        Json.parseToJsonElement(text) as? JsonObject
    } catch (e: SerializationException) {
        // Not JSON after all (a plain-text result that starts with a brace): no verdict to read.
        null
    } catch (e: IllegalArgumentException) {
        null
    }
}

private val WHITESPACE = Regex("\\s+")
private const val REQUEST_CHARS = 1_500
private const val ANSWER_CHARS = 2_000
private const val ARGS_CHARS = 160
private const val ERROR_CHARS = 120
private const val MAX_ACTIONS = 30
private const val FINDING_CHARS = 400
