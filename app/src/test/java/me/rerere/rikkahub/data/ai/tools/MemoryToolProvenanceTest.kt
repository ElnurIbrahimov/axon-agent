package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.memory.belief.BeliefSource
import me.rerere.rikkahub.data.ai.memory.belief.BeliefView
import me.rerere.rikkahub.data.ai.memory.belief.Provenance
import me.rerere.rikkahub.data.model.AssistantMemory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Memory plan 1.7 - memory_tool says where a new record came from (`source`, `hedge`), and
 * memory_search hits say how they are known when that is not a plain fact he said.
 */
class MemoryToolProvenanceTest {

    private val created = mutableListOf<Pair<String, Provenance>>()

    private fun tools(
        hits: List<AssistantMemory> = emptyList(),
        beliefs: Map<Int, BeliefView> = emptyMap(),
    ): List<Tool> = buildMemoryTools(
        json = Json,
        onCreation = { content, provenance ->
            created += content to provenance
            AssistantMemory(id = 1, content = content)
        },
        onUpdate = { id, content -> AssistantMemory(id = id, content = content) },
        onDelete = { true },
        onSearch = { _, _ -> hits },
        onBeliefs = { rows -> beliefs.filterKeys { id -> rows.any { it.id == id } } },
    )

    private fun belief(id: Int, source: BeliefSource, confidence: Double, hedge: String? = null, quiet: Boolean = false) =
        BeliefView(
            memoryId = id, source = source, hedge = hedge, conf0 = confidence, confidence = confidence,
            support = 0, against = 0, lastTestedAt = null, nextTestAt = null, labileUntil = null,
            hyperStage = 0, quiet = quiet, backfilled = true,
        )

    private fun create(arguments: String): Provenance = runBlocking {
        tools().first { it.name == "memory_tool" }.execute(Json.parseToJsonElement(arguments))
        created.last().second
    }

    @Test
    fun `create with source said and a hedge records both`() {
        val provenance = create("""{"action":"create","content":"User's dentist is on 15 Dec","source":"said","hedge":"maybe"}""")
        assertEquals(BeliefSource.SAID, provenance.source)
        assertEquals("maybe", provenance.hedge)
        assertTrue(provenance.toolSaid)
    }

    @Test
    fun `create without a source is the model's own inference`() {
        val provenance = create("""{"action":"create","content":"User seems to like mornings"}""")
        assertEquals(BeliefSource.INFERRED, provenance.source)
        assertFalse(provenance.toolSaid)
        assertNull(provenance.hedge)
    }

    @Test
    fun `the model cannot claim he typed it himself`() {
        val provenance = create("""{"action":"create","content":"User lives in Baku","source":"owner"}""")
        assertEquals(BeliefSource.INFERRED, provenance.source)
        assertFalse(provenance.toolSaid)
    }

    @Test
    fun `a blank hedge is dropped and a long one is cut`() {
        assertNull(create("""{"action":"create","content":"A","source":"said","hedge":"  "}""").hedge)
        val long = "maybe ".repeat(40)
        val hedge = create("""{"action":"create","content":"B","source":"said","hedge":"$long"}""").hedge!!
        assertTrue("hedge capped (${hedge.length})", hedge.length <= MEMORY_TOOL_HEDGE_MAX_CHARS)
    }

    @Test
    fun `the schema offers source and hedge`() {
        val schema = tools().first { it.name == "memory_tool" }.parameters() as InputSchema.Obj
        val source = schema.properties["source"]!!.jsonObject
        assertEquals(listOf("said", "inferred"), source["enum"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertTrue(schema.properties.containsKey("hedge"))
        assertEquals(listOf("action"), schema.required)
    }

    @Test
    fun `search hits say how they are known only when it is not plain`() = runBlocking {
        val hits = listOf(
            AssistantMemory(id = 1, content = "User lives in Baku"),
            AssistantMemory(id = 2, content = "User's dentist is on 15 Dec"),
            AssistantMemory(id = 3, content = "User seems to like mornings"),
            AssistantMemory(id = 4, content = "User's old address"),
        )
        val beliefs = mapOf(
            1 to belief(1, BeliefSource.SAID, 0.90),
            2 to belief(2, BeliefSource.SAID, 0.40, hedge = "maybe"),
            3 to belief(3, BeliefSource.INFERRED, 0.50),
            4 to belief(4, BeliefSource.SAID, 0.90, quiet = true),
        )
        val tool = tools(hits, beliefs).first { it.name == "memory_search" }
        val text = (tool.execute(Json.parseToJsonElement("""{"query":"x"}""")).first() as UIMessagePart.Text).text
        val rows = (Json.parseToJsonElement(text) as JsonArray).associate { element ->
            val row = element as JsonObject
            (row["id"] as JsonPrimitive).intOrNull!! to row
        }
        assertNull(rows.getValue(1)["how"])
        assertNull(rows.getValue(1)["confidence"])
        assertNull(rows.getValue(1)["quiet"])
        assertEquals("he said, unsure: 'maybe'", rows.getValue(2)["how"]?.jsonPrimitive?.content)
        assertEquals("unsure", rows.getValue(2)["confidence"]?.jsonPrimitive?.content)
        assertEquals("inferred by Axon, unconfirmed", rows.getValue(3)["how"]?.jsonPrimitive?.content)
        assertEquals("unsure", rows.getValue(3)["confidence"]?.jsonPrimitive?.content)
        assertEquals(true, rows.getValue(4)["quiet"]?.jsonPrimitive?.booleanOrNull)
    }

    @Test
    fun `search without beliefs keeps today's shape`() = runBlocking {
        val tool = tools(listOf(AssistantMemory(id = 7, content = "User loves coffee"))).first { it.name == "memory_search" }
        val text = (tool.execute(Json.parseToJsonElement("""{"query":"coffee"}""")).first() as UIMessagePart.Text).text
        assertEquals("""[{"id":7,"content":"User loves coffee"}]""", text)
    }
}
