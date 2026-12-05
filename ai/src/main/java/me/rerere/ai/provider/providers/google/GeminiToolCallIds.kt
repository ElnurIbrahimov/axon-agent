package me.rerere.ai.provider.providers.google

import kotlin.uuid.Uuid

/**
 * Tool-call ids for a Gemini response that carries none.
 *
 * Two rules, both about what happens around the id rather than inside one response:
 *
 *  - **Ids are unique per tracker, not just per name.** Every agent step is a new response, and
 *    the loop streams every step into the same assistant message. An id built from the tool name
 *    and an ordinal that restarts per response (`gemini-call-search_web-0`) made step 2's call
 *    collide with step 1's executed part: the handler dropped the new start and appended the
 *    new arguments onto the old call, so the second call never ran and the turn ended silently.
 *    The [scope] is random per tracker, so two responses can never mint the same id.
 *
 *  - **Each id-less functionCall is its own call.** The recorded trace
 *    (`stream-traces/generated/google-generateContent/gemini-tool`) sends one complete
 *    functionCall per event and never re-sends a growing one. Merging a call into an earlier one
 *    whose arguments it extends turned two searches ("Tokyo hotels", "Tokyo hotels Shibuya") into
 *    one. Two narrow cases still share an id: a byte-identical re-send of a call already seen
 *    (executing a duplicate twice is the worse failure), and arguments arriving for the
 *    immediately previous call of that name while it still has none (`{}` carries nothing that
 *    could make it a separate call).
 *
 * One instance per stream. Not thread-safe by design: a response is consumed sequentially.
 */
class GeminiToolCallIds(private val scope: String = Uuid.random().toString().take(8)) {

    /** name -> the calls seen for that name, as (id, argsJson), oldest first. */
    private val seen = mutableMapOf<String, MutableList<Pair<String, String>>>()

    fun idFor(name: String, argsJson: String): String {
        val args = normalize(argsJson)
        val calls = seen.getOrPut(name) { mutableListOf() }

        calls.firstOrNull { (_, previous) -> previous == args }?.let { return it.first }

        val last = calls.lastOrNull()
        if (last != null && last.second == EMPTY_ARGS) {
            calls[calls.lastIndex] = last.first to args
            return last.first
        }

        val id = "gemini-$scope-$name-${calls.size}"
        calls += id to args
        return id
    }

    private companion object {
        const val EMPTY_ARGS = "{}"

        /** A missing `args` and `{}` are the same statement: this call has no arguments yet. */
        fun normalize(argsJson: String): String {
            val trimmed = argsJson.trim()
            return if (trimmed.isEmpty() || trimmed == "null" || trimmed == EMPTY_ARGS) EMPTY_ARGS else trimmed
        }
    }
}
