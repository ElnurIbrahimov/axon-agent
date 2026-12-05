package me.rerere.rikkahub.subagent

import android.util.Log
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull

private const val TAG = "SubAgentRoster"

/**
 * Reads an assistant's sub-agent roster ([me.rerere.rikkahub.data.model.Assistant.subAgents])
 * one entry at a time. The assistants are stored as one JSON list, and the settings store drops
 * an assistant that does not decode; without this, one broken roster entry (a bad uuid, a field
 * of the wrong type) would take the whole assistant with it. Now only that entry goes, the other
 * entries stay, and a roster that is not a list at all reads as empty. Encoding is unchanged.
 */
object LenientSubAgentListSerializer : KSerializer<List<SubAgentProfile>> {
    private val delegate = ListSerializer(SubAgentProfile.serializer())

    override val descriptor: SerialDescriptor = delegate.descriptor

    override fun serialize(encoder: Encoder, value: List<SubAgentProfile>) {
        delegate.serialize(encoder, value)
    }

    override fun deserialize(decoder: Decoder): List<SubAgentProfile> {
        // Settings are only ever JSON here; any other format keeps the strict decode.
        val jsonDecoder = decoder as? JsonDecoder ?: return delegate.deserialize(decoder)
        val decoded = decodeRosterLeniently(jsonDecoder.json, jsonDecoder.decodeJsonElement())
        if (decoded.dropped > 0) {
            Log.w(TAG, "Skipped ${decoded.dropped} sub-agent roster entries that did not decode: ${decoded.firstError}")
        }
        return decoded.kept
    }
}

/** What a lenient roster read kept, how many entries it dropped, and the first reason. */
internal data class RosterDecode(
    val kept: List<SubAgentProfile>,
    val dropped: Int,
    val firstError: String? = null,
)

/** The decision half of [LenientSubAgentListSerializer], without logging (plain JVM tests). */
internal fun decodeRosterLeniently(json: Json, element: JsonElement): RosterDecode {
    if (element !is JsonArray) {
        // null, an object or a string where the list belongs: nothing usable, keep the assistant.
        return if (element is JsonNull) RosterDecode(emptyList(), 0)
        else RosterDecode(emptyList(), 1, "roster is not a JSON list")
    }
    var dropped = 0
    var firstError: String? = null
    val kept = element.mapNotNull { item ->
        try {
            json.decodeFromJsonElement(SubAgentProfile.serializer(), item)
        } catch (e: Exception) {
            // SerializationException, or IllegalArgumentException from a field serializer (a bad uuid).
            dropped++
            if (firstError == null) firstError = (e.message ?: e.javaClass.simpleName).take(200)
            null
        }
    }
    return RosterDecode(kept, dropped, firstError)
}
