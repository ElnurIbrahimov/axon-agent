package me.rerere.ai.provider.providers.openai

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Ten-lens 02-P2 - embedding responses are aligned by each element's `index`, never by
 * array position: a reordered multi-input response must not attach vectors to the wrong
 * inputs.
 */
class EmbeddingOrderTest {

    private fun element(index: Int, marker: Float): JsonObject = buildJsonObject {
        put("index", JsonPrimitive(index))
        put("embedding", JsonArray(listOf(JsonPrimitive(marker))))
    }

    private fun markers(elements: List<JsonElement>): List<String> =
        elements.map { it.jsonObject["embedding"]!!.jsonArray.first().jsonPrimitive.content }

    @Test
    fun `data elements are aligned by index, not array position`() {
        val data = JsonArray(listOf(element(2, 3f), element(0, 1f), element(1, 2f)))
        assertEquals(listOf("1.0", "2.0", "3.0"), markers(orderEmbeddingElements(data)))
    }

    @Test
    fun `a missing index keeps its relative position`() {
        // Stable sort: elements without an index (default 0) stay in arrival order.
        val noIndex = JsonArray(
            listOf(
                buildJsonObject { put("embedding", JsonArray(listOf(JsonPrimitive(9f)))) },
                element(0, 8f),
            ),
        )
        assertEquals(listOf("9.0", "8.0"), markers(orderEmbeddingElements(noIndex)))
    }
}
