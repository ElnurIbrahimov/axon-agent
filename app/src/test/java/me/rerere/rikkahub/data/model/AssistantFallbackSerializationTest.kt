package me.rerere.rikkahub.data.model

import kotlin.uuid.Uuid
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test

/** Wire-up round - the fallback list round-trips and stays back-compatible with old JSON. */
class AssistantFallbackSerializationTest {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Test
    fun `fallback list round-trips`() {
        val ids = listOf(Uuid.random(), Uuid.random())
        val assistant = Assistant(name = "test", fallbackModelIds = ids)
        val decoded = json.decodeFromString(Assistant.serializer(), json.encodeToString(Assistant.serializer(), assistant))
        assertEquals(ids, decoded.fallbackModelIds)
    }

    @Test
    fun `missing key decodes to an empty list`() {
        val legacy = json.encodeToString(Assistant.serializer(), Assistant(name = "legacy"))
        val decoded = json.decodeFromString(Assistant.serializer(), legacy)
        assertEquals(emptyList<Uuid>(), decoded.fallbackModelIds)
    }
}
