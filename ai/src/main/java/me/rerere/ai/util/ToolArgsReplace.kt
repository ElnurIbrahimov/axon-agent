package me.rerere.ai.util

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * Tool-args replace heuristic guard.
 *
 * Cumulative dialects (Gemini, some OpenAI-compatible gateways) re-send the FULL arguments
 * object on every event, so an incoming complete object must REPLACE the accumulated args.
 * Fragment dialects instead stream pieces that only make sense concatenated; the old
 * incoming-only test replaced on any standalone-parseable piece and silently dropped earlier
 * fragments (e.g. a `{"x":1}` fragment after `{"a":` then a re-send).
 *
 * The replace path is allowed when the incoming payload is a complete JSON object AND
 *  - the accumulated value is ALSO a complete JSON object (a genuine cumulative re-send), or
 *  - appending the incoming payload would NOT produce valid JSON (the sender restarted the
 *    object mid-stream; appending would corrupt the call, so the complete re-send is the repair).
 * Fragments that concatenate into valid JSON keep appending. (The audit's literal
 * previous-completeness rule alone would leave the mid-stream-restart case corrupted, so the
 * invalid-concatenation repair arm is kept and covered by tests.)
 *
 * Pure and parser-injected so both decoders share exactly the same decision.
 */
internal fun shouldReplaceToolArgs(
    previous: CharSequence,
    incoming: String,
    json: Json = Json,
): Boolean {
    if (previous.isBlank() || incoming.isBlank()) return false
    fun isCompleteObject(text: String): Boolean =
        runCatching { json.parseToJsonElement(text) }.getOrNull() is JsonObject
    // The same complete object again (identical parallel calls without ids, or a cumulative
    // re-send that did not grow) replaces: appending made {"x":1}{"x":1}, which no tool parses.
    if (previous.length == incoming.length && previous.toString() == incoming) return isCompleteObject(incoming)
    if (!isCompleteObject(incoming)) return false
    val previousText = previous.toString()
    if (isCompleteObject(previousText)) return true
    val concatenatedParses = runCatching { json.parseToJsonElement(previousText + incoming) }.isSuccess
    return !concatenatedParses
}
