package me.rerere.rikkahub.data.ai.memory.belief

import android.util.Log
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * The small facts a belief keeps in memory_belief.meta_json, one JSON object per row. Unknown keys
 * are kept as they are; an unreadable value reads as an empty object (and is logged) so one bad
 * row never stops a nightly pass.
 */
internal object BeliefMeta {
    // The hypercorrection cue lives under BeliefLedger.HYPER_CUE_KEY (the ledger writes it).

    /** Set (to the time) when a failed hypercorrection probe pinned the row. */
    const val HYPER_PIN = "hyper_pin"

    /** A pending "Check this" question for the owner: {"question": "...", "at": ms}. */
    const val CHECK_CARD = "check_card"

    /** When the nightly "make testable" call last looked at this belief and found no test. */
    const val TESTABLE_CHECKED_AT = "testable_checked_at"

    fun parse(metaJson: String?): JsonObject {
        if (metaJson.isNullOrBlank()) return JsonObject(emptyMap())
        return try {
            Json.parseToJsonElement(metaJson) as? JsonObject ?: JsonObject(emptyMap())
        } catch (e: IllegalArgumentException) {
            Log.w("BeliefMeta", "unreadable belief meta (${metaJson.length} chars); read as empty", e)
            JsonObject(emptyMap())
        }
    }

    fun has(metaJson: String?, key: String): Boolean = parse(metaJson)[key].let { it != null && it !is JsonNull }

    fun long(metaJson: String?, key: String): Long? = (parse(metaJson)[key] as? JsonPrimitive)?.longOrNull

    fun obj(metaJson: String?, key: String): JsonObject? = parse(metaJson)[key] as? JsonObject

    /** [metaJson] with [key] set to [value]. */
    fun with(metaJson: String?, key: String, value: JsonElement): String =
        JsonObject(parse(metaJson) + (key to value)).toString()
}
