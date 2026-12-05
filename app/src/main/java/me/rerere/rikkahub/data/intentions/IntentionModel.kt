package me.rerere.rikkahub.data.intentions

import android.util.Log
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import me.rerere.rikkahub.data.db.entity.IntentionCueEntity
import me.rerere.rikkahub.utils.JsonInstant

private const val TAG = "Intentions"

/** What brings a commitment back to mind (memory plan 2, cue-fired intentions). */
object CueTypes {
    const val PERSON = "person"
    const val APP = "app"
    const val WIFI_CHARGING = "wifi_charging"
    const val CALENDAR = "calendar"
    const val TOPIC = "topic"
    const val PLACE = "place"

    val ALL = setOf(PERSON, APP, WIFI_CHARGING, CALENDAR, TOPIC, PLACE)
}

/** draft -> armed -> fired -> done; never cancels; expiry expires. */
object CueStates {
    const val DRAFT = "draft"
    const val ARMED = "armed"
    const val FIRED = "fired"
    const val DONE = "done"
    const val CANCELLED = "cancelled"
    const val EXPIRED = "expired"

    /** States nothing moves out of. */
    val TERMINAL = setOf(DONE, CANCELLED, EXPIRED)
}

/** Who set the cue: he asked for it, extraction proposed it, or the agent's tool added it for him. */
object CueOrigins {
    const val EXPLICIT = "explicit"
    const val IMPLICIT = "implicit"
    const val TOOL = "tool"
}

/**
 * The cue itself, stored as `cue_json`. Only the fields of its [type] are read:
 * person + aliases; pkg + appLabel; titleContains + minutesBefore; keywords; placeKey + placeLabel.
 */
@Serializable
data class CueSpec(
    val type: String,
    val person: String? = null,
    val aliases: List<String> = emptyList(),
    val pkg: String? = null,
    val appLabel: String? = null,
    val titleContains: String? = null,
    val minutesBefore: Int? = null,
    val keywords: List<String> = emptyList(),
    val placeKey: String? = null,
    val placeLabel: String? = null,
)

/** What can happen to a cue; [IntentionLifecycle.next] decides what it does. */
sealed interface CueEvent {
    data object Arm : CueEvent
    data class Matched(val atMs: Long) : CueEvent
    data class NotNow(val atMs: Long) : CueEvent
    data object Never : CueEvent
    data object Done : CueEvent
    data object CommitmentClosed : CueEvent
    data object Expire : CueEvent
}

/** `cue_json` codec. A row that does not decode is skipped (and logged), never fired. */
object CueSpecs {
    fun encode(spec: CueSpec): String = JsonInstant.encodeToString(CueSpec.serializer(), spec)

    fun decode(json: String): CueSpec? = try {
        JsonInstant.decodeFromString(CueSpec.serializer(), json)
    } catch (e: SerializationException) {
        Log.w(TAG, "cue_json did not decode", e)
        null
    } catch (e: IllegalArgumentException) {
        Log.w(TAG, "cue_json did not decode", e)
        null
    }
}

/** The cue this row holds, or null when its JSON is unreadable. */
fun IntentionCueEntity.spec(): CueSpec? = CueSpecs.decode(cueJson)

/** True when the phone cannot watch for this cue (a permission or a known place is missing). */
val IntentionCueEntity.unavailable: Boolean
    get() = IntentionMeta.read(metaJson)[IntentionMeta.UNAVAILABLE]?.let { (it as? JsonPrimitive)?.booleanOrNull } == true

/** Until when a "not now" keeps this cue quiet; null when it is not cooling down. */
val IntentionCueEntity.cooldownUntil: Long?
    get() = IntentionMeta.long(metaJson, IntentionMeta.COOLDOWN_UNTIL)

/** How many times he answered "not now" (or dismissed the reminder). */
val IntentionCueEntity.notNowCount: Int
    get() = (IntentionMeta.read(metaJson)[IntentionMeta.NOT_NOW] as? JsonPrimitive)?.intOrNull ?: 0

/** `meta_json`: a small JSON object of lifecycle extras. */
internal object IntentionMeta {
    const val COOLDOWN_UNTIL = "cooldown_until"
    const val NOT_NOW = "not_now"
    const val UNAVAILABLE = "unavailable"

    fun read(metaJson: String?): JsonObject {
        if (metaJson.isNullOrBlank()) return JsonObject(emptyMap())
        return try {
            JsonInstant.parseToJsonElement(metaJson) as? JsonObject ?: JsonObject(emptyMap())
        } catch (e: SerializationException) {
            Log.w(TAG, "meta_json did not parse; starting it afresh", e)
            JsonObject(emptyMap())
        }
    }

    fun long(metaJson: String?, key: String): Long? = (read(metaJson)[key] as? JsonPrimitive)?.longOrNull

    /** [metaJson] with [key] set to [value], or removed when [value] is null; null when empty. */
    fun with(metaJson: String?, key: String, value: JsonElement?): String? {
        val next = read(metaJson).toMutableMap()
        if (value == null) next.remove(key) else next[key] = value
        return if (next.isEmpty()) null else JsonObject(next).toString()
    }
}
