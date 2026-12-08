package me.rerere.rikkahub.data.datastore

import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.common.android.Logging
import me.rerere.search.SearchServiceOptions

/**
 * Decodes a JSON list one entry at a time: an entry this build cannot read (a kind it no longer
 * defines, a broken field) is dropped instead of failing the whole document, so a backup or an
 * older settings file that still lists a removed kind restores without that entry. Encoding is
 * the plain list encoding, so known entries are written and read exactly as before.
 *
 * Use it on a field with `@Serializable(with = ...)` through an `object` that fixes [element].
 */
open class LenientListSerializer<T>(
    private val element: KSerializer<T>,
    private val tag: String,
) : KSerializer<List<T>> {
    private val delegate = ListSerializer(element)

    override val descriptor: SerialDescriptor = delegate.descriptor

    override fun serialize(encoder: Encoder, value: List<T>) {
        delegate.serialize(encoder, value)
    }

    override fun deserialize(decoder: Decoder): List<T> {
        // Per-entry tolerance only applies to JSON; any other format uses the strict delegate.
        val jsonDecoder = decoder as? JsonDecoder ?: return delegate.deserialize(decoder)
        val array = jsonDecoder.decodeJsonElement()
        if (array !is JsonArray) {
            // Not a list at all: decode it strictly rather than guess.
            return jsonDecoder.json.decodeFromJsonElement(delegate, array)
        }
        return array.mapNotNull { item ->
            try {
                jsonDecoder.json.decodeFromJsonElement(element, item)
            } catch (e: IllegalArgumentException) {
                // SerializationException (an unknown kind), or a field serializer's
                // IllegalArgumentException (a bad uuid). Only the kind is logged: the entry
                // itself can hold a key.
                val kind = ((item as? JsonObject)?.get("type") as? JsonPrimitive)?.content?.take(40)
                Logging.log(tag, "Dropped an unreadable entry (type=$kind): ${e::class.simpleName}")
                null
            }
        }
    }
}

/** [Settings.searchServices]: a search service kind this build removed is dropped on restore. */
object LenientSearchServiceListSerializer :
    LenientListSerializer<SearchServiceOptions>(SearchServiceOptions.serializer(), "SearchServices")
