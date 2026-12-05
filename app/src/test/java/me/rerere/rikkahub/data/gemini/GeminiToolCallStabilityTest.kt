package me.rerere.rikkahub.data.gemini

import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.providers.google.GeminiToolCallIds
import me.rerere.ai.ui.MessageChunk
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageChoice
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-10-22 ten-lens L02-1 / L02-2 - Gemini OAuth streaming identity and terminal reason.
 *
 * The bug: GoogleProvider minted `Uuid.random()` for a `functionCall` without an id. Cloud Code
 * Assist streams one call as several events with cumulative args, so each event became a NEW
 * Tool part (the adapter's replace/append bookkeeping keys on the id and never matched) and the
 * loop executed N partial calls. `finishReason` was decoded and dropped, so a MAX_TOKENS cut
 * looked like a natural end.
 */
class GeminiToolCallStabilityTest {

    private fun chunk(
        parts: List<UIMessagePart>,
        finishReason: String? = null,
    ) = MessageChunk(
        id = "chunk",
        model = "gemini",
        choices = listOf(
            UIMessageChoice(
                index = 0,
                delta = UIMessage(role = MessageRole.ASSISTANT, parts = parts),
                message = null,
                finishReason = finishReason,
            ),
        ),
    )

    private fun tool(id: String, args: String, name: String = "search_web") = UIMessagePart.Tool(
        toolCallId = id,
        toolName = name,
        input = args,
        output = emptyList(),
    )

    @Test
    fun `arguments arriving for a call that had none keep its id`() {
        val ids = GeminiToolCallIds()
        val first = ids.idFor("search_web", "{}")
        val second = ids.idFor("search_web", """{"q":"weather"}""")
        assertEquals("an empty-args event and its arguments are one call", first, second)
    }

    @Test
    fun `a call whose args extend an earlier call is a separate call`() {
        // The recorded Gemini trace sends complete calls, one per event; extending an earlier
        // query is a second search ("Tokyo hotels", then "Tokyo hotels Shibuya").
        val ids = GeminiToolCallIds()
        val a = ids.idFor("search_web", """{"q":"Tokyo hotels"}""")
        val b = ids.idFor("search_web", """{"q":"Tokyo hotels Shibuya"}""")
        assertNotEquals(a, b)
    }

    @Test
    fun `two streams never mint the same id`() {
        // Every agent step is a new stream into the same assistant message.
        assertNotEquals(
            GeminiToolCallIds().idFor("search_web", """{"q":"a"}"""),
            GeminiToolCallIds().idFor("search_web", """{"q":"b"}"""),
        )
    }

    @Test
    fun `one shared tracker separates calls across stream events`() {
        // The Cloud Code Assist path parses each SSE event separately; it must share one tracker
        // for the whole stream, or every event's first call gets the same id.
        val wire = me.rerere.ai.provider.providers.google.GoogleProvider(okhttp3.OkHttpClient())
        val model = me.rerere.ai.provider.Model(modelId = "gemini-2.5-pro")
        val ids = GeminiToolCallIds()
        fun event(q: String) = kotlinx.serialization.json.Json.parseToJsonElement(
            """{"candidates":[{"content":{"role":"model","parts":[{"functionCall":{"name":"search_web","args":{"q":"$q"}}}]}}]}""",
        ) as kotlinx.serialization.json.JsonObject
        fun idOf(chunk: MessageChunk?) =
            chunk!!.choices.single().delta!!.parts.filterIsInstance<UIMessagePart.Tool>().single().toolCallId

        val a = idOf(wire.parseStreamCandidates(event("weather"), model, ids))
        val b = idOf(wire.parseStreamCandidates(event("news"), model, ids))
        assertNotEquals(a, b)
    }

    @Test
    fun `parallel calls with one name get distinct ids`() {
        val ids = GeminiToolCallIds()
        val a = ids.idFor("search_web", """{"q":"weather"}""")
        val b = ids.idFor("search_web", """{"q":"news"}""")
        val c = ids.idFor("search_web", """{"q":"stocks"}""")

        assertEquals("three calls, three ids", 3, setOf(a, b, c).size)
        assertNotEquals(a, b)
        assertNotEquals(b, c)
    }

    @Test
    fun `different names never share an id even with equal args`() {
        val ids = GeminiToolCallIds()
        assertNotEquals(
            ids.idFor("search_web", """{"q":"x"}"""),
            ids.idFor("read_file", """{"q":"x"}"""),
        )
    }

    @Test
    fun `three same-name calls streamed over three events each start once`() {
        // The exact shipped shape: one functionCall per event, same tool name, different queries.
        // Before the argument-based tracker all three ids were identical and the adapter emitted
        // a single ToolCallStart.
        val ids = GeminiToolCallIds()
        val adapter = GeminiStreamChunkAdapter()
        var starts = 0

        listOf("""{"q":"weather"}""", """{"q":"news"}""", """{"q":"stocks"}""").forEach { args ->
            val id = ids.idFor("search_web", args)
            val out = adapter.translate(chunk(listOf(tool(id, args))))
            starts += out.count { it is StreamChunk.ToolCallStart }
        }

        assertEquals("every parallel call must start its own tool call", 3, starts)
    }

    @Test
    fun `a call streamed over two events starts once and replaces its args`() {
        val adapter = GeminiStreamChunkAdapter()
        val ids = GeminiToolCallIds()
        val first = ids.idFor("search_web", "{}")
        val second = ids.idFor("search_web", """{"q":"weather"}""")
        assertEquals(first, second)

        val a = adapter.translate(chunk(listOf(tool(first, "{}"))))
        val b = adapter.translate(chunk(listOf(tool(second, """{"q":"weather"}"""))))

        assertEquals(
            "the first event must start the call",
            1,
            a.count { it is StreamChunk.ToolCallStart },
        )
        assertEquals(
            "the second event must NOT start a second call",
            0,
            b.count { it is StreamChunk.ToolCallStart },
        )
        val delta = b.filterIsInstance<StreamChunk.ToolCallDelta>().single()
        assertEquals(first, delta.id)
        assertTrue("cumulative args replace, not append", delta.replace)
    }

    @Test
    fun `parallel calls in one event each start once`() {
        val adapter = GeminiStreamChunkAdapter()
        val ids = GeminiToolCallIds()
        val a = ids.idFor("search_web", """{"q":"a"}""")
        val b = ids.idFor("read_file", """{"path":"/x"}""")

        val out = adapter.translate(
            chunk(listOf(tool(a, """{"q":"a"}"""), tool(b, """{"path":"/x"}""", name = "read_file"))),
        )
        assertEquals(2, out.count { it is StreamChunk.ToolCallStart })
    }

    @Test
    fun `the terminal finish reason survives to the finish chunk`() {
        val adapter = GeminiStreamChunkAdapter()
        adapter.translate(chunk(listOf(UIMessagePart.Text("partial")), finishReason = "MAX_TOKENS"))
        val finish = adapter.finish()
        assertEquals("MAX_TOKENS", (finish as StreamChunk.Finish).finishReason)
    }

    @Test
    fun `a clean stop is reported as STOP`() {
        val adapter = GeminiStreamChunkAdapter()
        adapter.translate(chunk(listOf(UIMessagePart.Text("done")), finishReason = "STOP"))
        assertEquals("STOP", (adapter.finish() as StreamChunk.Finish).finishReason)
    }
}
