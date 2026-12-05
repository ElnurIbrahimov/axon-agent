package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.data.repository.MemoryRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

/** Phase 7a (M4) - the model-facing memory_search tool: shape, clamping, required query. */
class MemorySearchToolTest {

    private fun searchTool(
        onSearch: suspend (String, Int) -> List<AssistantMemory>,
    ) = buildMemoryTools(
        json = Json,
        onCreation = { content, _ -> AssistantMemory(id = 1, content = content) },
        onUpdate = { id, content -> AssistantMemory(id = id, content = content) },
        onDelete = { true },
        onSearch = onSearch,
    ).first { it.name == "memory_search" }

    private fun execute(parts: List<UIMessagePart>): String =
        (parts.first() as UIMessagePart.Text).text

    @Test
    fun `returns id and content json with the default limit`() = runBlocking {
        var received: Pair<String, Int>? = null
        val tool = searchTool { query, limit ->
            received = query to limit
            listOf(
                AssistantMemory(id = 7, content = "User loves coffee"),
                AssistantMemory(id = 9, content = "User has a dog named Rex"),
            )
        }

        val text = execute(tool.execute(Json.parseToJsonElement("""{"query":"coffee"}""")))

        assertEquals("coffee" to 8, received)
        val array = Json.parseToJsonElement(text).jsonArray
        assertEquals(2, array.size)
        assertEquals(7, array[0].jsonObject["id"]?.jsonPrimitive?.content?.toInt())
        assertEquals("User loves coffee", array[0].jsonObject["content"]?.jsonPrimitive?.content)
    }

    @Test
    fun `limit is clamped to the repository cap and floor`() = runBlocking {
        var received = 0
        val tool = searchTool { _, limit ->
            received = limit
            emptyList()
        }

        tool.execute(Json.parseToJsonElement("""{"query":"x","limit":99}"""))
        assertEquals(MemoryRepository.SEARCH_TOOL_LIMIT_MAX, received)

        tool.execute(Json.parseToJsonElement("""{"query":"x","limit":0}"""))
        assertEquals(1, received)
    }

    @Test
    fun `query is required`() {
        val tool = searchTool { _, _ -> emptyList() }
        assertThrows(IllegalStateException::class.java) {
            runBlocking { tool.execute(Json.parseToJsonElement("""{}""")) }
        }
    }

    @Test
    fun `records carry staleness context when known`() = runBlocking {
        // ten-lens 2026-10-12 (improvement I2.1) - the model used to edit blind: only
        // {id, content}. Age / last-touch / tags / pinned now ride along when they exist.
        val now = System.currentTimeMillis()
        val tool = searchTool { _, _ ->
            listOf(
                AssistantMemory(
                    id = 11,
                    content = "User lives in Baku",
                    createdAt = now - 3 * 86_400_000L - 300_000L,
                    updatedAt = now - 86_400_000L - 300_000L,
                    tags = "home,travel",
                    pinned = true,
                ),
                AssistantMemory(id = 12, content = "No provenance record"),
            )
        }

        val text = execute(tool.execute(Json.parseToJsonElement("""{"query":"where"}""")))
        val array = Json.parseToJsonElement(text).jsonArray

        val enriched = array[0].jsonObject
        assertEquals(3L, enriched["age_days"]?.jsonPrimitive?.content?.toLong())
        assertEquals(1L, enriched["updated_days_ago"]?.jsonPrimitive?.content?.toLong())
        assertEquals("home,travel", enriched["tags"]?.jsonPrimitive?.content)
        assertEquals("true", enriched["pinned"]?.jsonPrimitive?.content)

        // Records without provenance stay terse: no null noise in the payload.
        val terse = array[1].jsonObject
        assertFalse(terse.containsKey("age_days"))
        assertFalse(terse.containsKey("updated_days_ago"))
        assertFalse(terse.containsKey("tags"))
        assertFalse(terse.containsKey("pinned"))
    }

    @Test
    fun `memoryAgeDays floors at zero and passes through null`() {
        assertNull(memoryAgeDays(null, 1_000L))
        assertEquals(0L, memoryAgeDays(1_000L, 500L))
        assertEquals(3L, memoryAgeDays(0L, 3 * 86_400_000L + 5L))
    }
}
