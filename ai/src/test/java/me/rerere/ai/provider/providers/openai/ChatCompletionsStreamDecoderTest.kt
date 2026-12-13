package me.rerere.ai.provider.providers.openai

import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.ui.OpenRouterReasoningMetadata
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * deep-10 02-F2 - a single unknown annotation type must not abort the whole SSE event.
 * Newer providers add annotation types (file_citation, web_search_result, ...); the old
 * `error("unknown annotation type: ...")` dropped every text/reasoning/tool delta of the
 * event that carried one unrecognized citation.
 */
class ChatCompletionsStreamDecoderTest {

    private val SYNTHETIC_FIRST = Regex("call_[0-9a-f]{8}_0")

    private fun deltaEvent(deltaJson: String): SseEvent =
        SseEvent(data = """{"id":"c1","model":"m","choices":[{"delta":$deltaJson}]}""")

    @Test
    fun `two images streamed one after another stay two images`() {
        val decoder = ChatCompletionsStreamDecoder()
        val chunks = listOf("AAAA", "BBBB").flatMap { data ->
            decoder.accept(deltaEvent("""{"images":[{"type":"image_url","image_url":{"url":"data:image/png;base64,$data"}}]}""")).chunks
        }

        val starts = chunks.filterIsInstance<StreamChunk.ImageStart>()
        assertEquals(2, starts.size)
        assertEquals(2, starts.map { it.id }.distinct().size)
        val byImage = chunks.filterIsInstance<StreamChunk.ImageDelta>().groupBy { it.id }.mapValues { (_, d) -> d.joinToString("") { it.data } }
        assertEquals(listOf("AAAA", "BBBB"), starts.map { byImage[it.id] })
    }

    @Test
    fun `unknown annotation types are skipped while content and known citations survive`() {
        val decoder = ChatCompletionsStreamDecoder()
        val result = decoder.accept(
            deltaEvent(
                """{"content":"hello world","annotations":[{"type":"file_citation","file_id":"f1"},{"type":"url_citation","url_citation":{"title":"T","url":"https://example.com"}}]}"""
            )
        )

        val text = result.chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text }
        assertEquals("hello world", text)

        val annotations = result.chunks.filterIsInstance<StreamChunk.Annotations>().flatMap { it.annotations }
        assertEquals(1, annotations.size)
        val citation = annotations.single()
        assertTrue(citation is UIMessageAnnotation.UrlCitation)
        assertEquals("https://example.com", (citation as UIMessageAnnotation.UrlCitation).url)
    }

    @Test
    fun `event with only unknown annotations still decodes its content`() {
        val decoder = ChatCompletionsStreamDecoder()
        val result = decoder.accept(
            deltaEvent("""{"content":"text survives","annotations":[{"type":"web_search_result"}]}""")
        )

        assertEquals(
            "text survives",
            result.chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text },
        )
        assertTrue(result.chunks.filterIsInstance<StreamChunk.Annotations>().isEmpty())
    }

    @Test
    fun `empty-string tool id falls back to the synthetic id`() {
        val decoder = ChatCompletionsStreamDecoder()
        val result = decoder.accept(
            deltaEvent(
                """{"tool_calls":[{"index":0,"id":"","function":{"name":"web_search","arguments":""}}]}"""
            )
        )
        val start = result.chunks.filterIsInstance<StreamChunk.ToolCallStart>().single()
        assertTrue("synthetic id expected, got ${start.id}", SYNTHETIC_FIRST.matches(start.id))
    }

    @Test
    fun `synthetic ids differ between steps even when the host sends no response id`() {
        // Each step is a new request and a new decoder. With the response id as the prefix, a
        // host sending a blank or constant id gave step 2's first call step 1's id, so the
        // handler took it for the executed call and the new call never ran.
        fun firstId(): String = ChatCompletionsStreamDecoder().accept(
            deltaEvent("""{"tool_calls":[{"index":0,"function":{"name":"web_search","arguments":"{}"}}]}"""),
        ).chunks.filterIsInstance<StreamChunk.ToolCallStart>().single().id
        val step1 = firstId()
        val step2 = firstId()
        assertTrue(step1 != step2)
        // No ':' either: Claude's tool-id pattern rejects it after a model switch.
        assertTrue(!step1.contains(':'))
    }

    @Test
    fun `a late real id does not re-key an already-open tool`() {
        val decoder = ChatCompletionsStreamDecoder()
        // First delta carries no id at all: the tool opens under its synthetic id.
        decoder.accept(
            deltaEvent("""{"tool_calls":[{"index":0,"function":{"name":"web_search","arguments":"{\"q\":\"x\"}"}}]}""")
        )
        // A later delta for the same index carries the real id: re-keying it here used to
        // open a second, empty tool part while its arguments left the first one hanging.
        val result = decoder.accept(
            deltaEvent("""{"tool_calls":[{"index":0,"id":"call_real","function":{"arguments":" rest"}}]}""")
        )
        assertTrue(
            "no second tool may open",
            result.chunks.filterIsInstance<StreamChunk.ToolCallStart>().isEmpty(),
        )
        val delta = result.chunks.filterIsInstance<StreamChunk.ToolCallDelta>().single()
        assertTrue("delta targets the open tool, got ${delta.id}", SYNTHETIC_FIRST.matches(delta.id))
    }

    @Test
    fun `index-less parallel tool calls open one slot per new id`() {
        val decoder = ChatCompletionsStreamDecoder()
        // Full-protocol round - index-less dialect: call A opens with its id, its argument
        // deltas arrive id-less after it.
        decoder.accept(
            deltaEvent("""{"tool_calls":[{"id":"call_A","function":{"name":"alpha","arguments":"{\"x\":"}}]}""")
        )
        val aDelta = decoder.accept(
            deltaEvent("""{"tool_calls":[{"function":{"arguments":"1}"}}]}""")
        )
        assertEquals(
            "call_A",
            aDelta.chunks.filterIsInstance<StreamChunk.ToolCallDelta>().single().id,
        )
        // Call B opens in a later chunk. Previously every chunk reused fallback slot 0: the
        // late-id guard suppressed B's start and its arguments concatenated onto call A.
        val second = decoder.accept(
            deltaEvent("""{"tool_calls":[{"id":"call_B","function":{"name":"beta","arguments":"{\"y\":2}"}}]}""")
        )
        assertEquals(
            "call_B",
            second.chunks.filterIsInstance<StreamChunk.ToolCallStart>().singleOrNull()?.id,
        )
        // Id-less argument deltas keep flowing into the most recently opened call.
        val bDelta = decoder.accept(
            deltaEvent("""{"tool_calls":[{"function":{"arguments":" extra"}}]}""")
        )
        assertEquals(
            "call_B",
            bDelta.chunks.filterIsInstance<StreamChunk.ToolCallDelta>().single().id,
        )
    }

    @Test
    fun `array-form content parts decode their text`() {
        val decoder = ChatCompletionsStreamDecoder()
        val result = decoder.accept(
            deltaEvent("""{"content":[{"type":"text","text":"hello "},{"type":"text","text":"world"}]}""")
        )
        assertEquals(
            "hello world",
            result.chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text },
        )
    }

    @Test
    fun `DONE with surrounding whitespace still completes the stream`() {
        val decoder = ChatCompletionsStreamDecoder()
        val result = decoder.accept(SseEvent(data = "[DONE] "))
        org.junit.Assert.assertTrue(result.completed)
    }

    @Test
    fun `null error element does not abort the event`() {
        // deep-20 C22 - "error":null keep-alives used to throw through parseErrorDetail.
        val decoder = ChatCompletionsStreamDecoder()
        val result = decoder.accept(
            SseEvent(data = """{"id":"c1","choices":[{"delta":{"content":"ok"}}],"error":null}""")
        )
        assertEquals("ok", result.chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text })
    }

    @Test
    fun `a malformed line is skipped while valid lines survive`() {
        // deep-20 C22 - per-line salvage.
        val decoder = ChatCompletionsStreamDecoder()
        val result = decoder.accept(
            SseEvent(data = "{not json\n" + """{"id":"c1","choices":[{"delta":{"content":"kept"}}]}""")
        )
        assertEquals("kept", result.chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text })
    }

    @Test
    fun `a complete JSON args re-send replaces instead of appending`() {
        // deep-20 C22 - the Google decoder's replace heuristic, ported.
        val decoder = ChatCompletionsStreamDecoder()
        decoder.accept(
            deltaEvent("""{"tool_calls":[{"index":0,"id":"call_1","function":{"name":"web_search","arguments":"{\"q\":"}}]}""")
        )
        val second = decoder.accept(
            deltaEvent("""{"tool_calls":[{"index":0,"function":{"arguments":"{\"q\":\"cats\"}"}}]}""")
        )
        val delta = second.chunks.filterIsInstance<StreamChunk.ToolCallDelta>().last()
        assertTrue("replace expected", delta.replace)
        assertEquals("{\"q\":\"cats\"}", delta.inputDelta)
    }

    @Test
    fun `a resent tool name is emitted only once`() {
        // deep-20 C22 - per-id name emit.
        val decoder = ChatCompletionsStreamDecoder()
        decoder.accept(
            deltaEvent("""{"tool_calls":[{"index":0,"id":"call_1","function":{"name":"web_search","arguments":"{"}}]}""")
        )
        val second = decoder.accept(
            deltaEvent("""{"tool_calls":[{"index":0,"function":{"name":"web_search","arguments":"}"}}]}""")
        )
        val deltas = second.chunks.filterIsInstance<StreamChunk.ToolCallDelta>()
        assertTrue("name must not repeat", deltas.all { it.toolNameDelta.isEmpty() })
    }

    @Test
    fun `a scalar fragment keeps appending instead of replacing`() {
        // deep-20 C36 - a numeric-only fragment ("5") parses standalone but is NOT a
        // complete args OBJECT; treating it as one wiped the accumulated args and the
        // next fragment produced `5"}` (the DeepSeek chat trace replay caught exactly this).
        val decoder = ChatCompletionsStreamDecoder()
        val handler = StreamChunkHandler(Model(modelId = "fixture-model"))
        var messages = listOf(UIMessage.user("fixture input"))

        fun feed(argumentsJson: String) {
            decoder
                .accept(
                    deltaEvent(
                        """{"tool_calls":[{"index":0,"id":"call_1","function":{"name":"web_search","arguments":"$argumentsJson"}}]}"""
                    )
                )
                .chunks
                .forEach { messages = handler.handle(messages, it) }
        }

        // The arguments payloads are JSON-escaped inside the event body; the decoder
        // unescapes them back into the tool-args string (see the sibling replace test).
        feed("{\\\"q\\\":\\\"202")
        feed("5")
        feed("\\\"}")

        val tool = messages.last().parts.filterIsInstance<UIMessagePart.Tool>().single()
        assertEquals("{\"q\":\"2025\"}", tool.input)
        assertFalse("the accumulated args must stay parseable", tool.input.contains("\"}\"}"))
    }

    @Test
    fun `reasoning details are built once at the end of the reasoning, not per chunk`() {
        val decoder = ChatCompletionsStreamDecoder()
        val pieces = listOf("I ", "need ", "to think.")
        val chunks = pieces.flatMap { piece ->
            decoder.accept(
                deltaEvent("""{"reasoning":"$piece","reasoning_details":[{"type":"reasoning.text","index":0,"text":"$piece","format":"anthropic-claude-v1"}]}"""),
            ).chunks
        } + decoder.accept(
            deltaEvent("""{"reasoning_details":[{"type":"reasoning.text","index":0,"signature":"sig-A"}]}"""),
        ).chunks + decoder.accept(deltaEvent("""{"content":"Answer"}""")).chunks

        // Mid-stream chunks no longer carry a rebuilt copy of everything so far.
        assertTrue(chunks.filterIsInstance<StreamChunk.ReasoningDelta>().all { it.metadata == null })
        val end = chunks.filterIsInstance<StreamChunk.ReasoningEnd>().single()
        val detail = end.metadata!!["openrouter_reasoning_details"]!!.toString()
        assertTrue(detail, detail.contains("\"text\":\"I need to think.\""))
        assertTrue(detail, detail.contains("\"signature\":\"sig-A\""))
        assertTrue(detail, detail.contains("\"format\":\"anthropic-claude-v1\""))

        var messages = listOf(UIMessage.user("q"))
        val handler = StreamChunkHandler(Model(modelId = "m"))
        chunks.forEach { messages = handler.handle(messages, it) }
        val reasoning = messages.last().parts.filterIsInstance<UIMessagePart.Reasoning>().single()
        assertEquals("I need to think.", reasoning.reasoning)
        assertEquals(end.metadata, reasoning.metadata)
    }

    @Test
    fun `a pretty-printed payload over several data lines still decodes`() {
        // SSE joins a multi-line data: payload with "\n"; reading it line by line dropped every
        // delta a pretty-printing proxy sent.
        val pretty = """
            {
              "id": "c1",
              "choices": [
                {"delta": {"content": "hello"}}
              ]
            }
        """.trimIndent()
        val result = ChatCompletionsStreamDecoder().accept(SseEvent(data = pretty))
        assertEquals("hello", result.chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text })
    }

    /** One reasoning_details entry of OpenRouter's Gemini 3 dialect. */
    private fun detail(index: Int, fields: String) = """{"index":$index,"format":"google-gemini-v1",$fields}"""

    private fun call(index: Int, id: String, city: String) =
        """{"index":$index,"id":"$id","type":"function","function":{"name":"get_weather","arguments":"{\"city\":\"$city\"}"}}"""

    private fun replayed(chunks: List<StreamChunk>): UIMessage {
        var messages = listOf(UIMessage.user("Weather in Baku and Paris?"))
        val handler = StreamChunkHandler(Model(modelId = "google/gemini-3-pro"))
        chunks.forEach { messages = handler.handle(messages, it) }
        return messages.last()
    }

    private fun detailsOf(part: UIMessagePart.Reasoning): List<String> =
        part.metadataAs<OpenRouterReasoningMetadata>()?.reasoningDetails.orEmpty().map { it.toString() }

    @Test
    fun `a parallel batch with a reasoning detail per call keeps arrival order and replays as one turn`() {
        // OpenRouter + Gemini 3: a thought, then each parallel call in the same delta as its
        // encrypted signature. The parts follow arrival order, [R, T0, R, T1]; the second reasoning
        // part used to carry every detail again, and replay split the batch into two turns.
        val decoder = ChatCompletionsStreamDecoder()
        val events = listOf(
            """{"reasoning":"Two cities.","reasoning_details":[${detail(0, "\"type\":\"reasoning.text\",\"text\":\"Two cities.\"")}]}""",
            """{"reasoning_details":[${detail(1, "\"type\":\"reasoning.encrypted\",\"data\":\"sig-a\",\"id\":\"tool_a\"")}],"tool_calls":[${call(0, "tool_a", "Baku")}]}""",
            """{"reasoning_details":[${detail(2, "\"type\":\"reasoning.encrypted\",\"data\":\"sig-b\",\"id\":\"tool_b\"")}],"tool_calls":[${call(1, "tool_b", "Paris")}]}""",
        )
        val chunks = events.flatMap { decoder.accept(deltaEvent(it)).chunks } +
            decoder.accept(SseEvent(data = """{"id":"c1","choices":[{"delta":{},"finish_reason":"tool_calls"}]}""")).chunks +
            decoder.accept(SseEvent(data = "[DONE]")).chunks

        val reply = replayed(chunks)
        assertEquals(
            "the chat shows the parts in the order they arrived",
            listOf("reasoning", "tool", "reasoning", "tool"),
            reply.parts.map { if (it is UIMessagePart.Reasoning) "reasoning" else if (it is UIMessagePart.Tool) "tool" else "other" },
        )
        val reasoning = reply.parts.filterIsInstance<UIMessagePart.Reasoning>()
        assertEquals("the first part: the thought and the first call's detail", 2, detailsOf(reasoning[0]).size)
        assertEquals("the second part: only its own detail", 1, detailsOf(reasoning[1]).size)
        assertTrue(detailsOf(reasoning[1]).single().contains("sig-b"))
        assertEquals(1, reasoning[1].metadataAs<OpenRouterReasoningMetadata>()?.afterToolCalls)
        assertEquals(
            listOf("Baku", "Paris"),
            reply.parts.filterIsInstance<UIMessagePart.Tool>().map { it.input.substringAfter("\"city\":\"").substringBefore("\"") },
        )

        // Replayed after both calls ran: one assistant turn with both calls and all three details.
        val ran = reply.copy(parts = reply.parts.map { part ->
            if (part is UIMessagePart.Tool) part.copy(output = listOf(UIMessagePart.Text("sunny"))) else part
        })
        val method = ChatCompletionsAPI::class.java.getDeclaredMethod(
            "buildMessages",
            List::class.java,
            Boolean::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
            List::class.java,
        )
        method.isAccessible = true
        val wire = method.invoke(
            ChatCompletionsAPI(okhttp3.OkHttpClient(), me.rerere.ai.util.KeyRoulette.default()),
            listOf(UIMessage.user("Weather in Baku and Paris?"), ran),
            true,
            false,
            true,
            listOf(me.rerere.ai.provider.Modality.TEXT),
        ) as kotlinx.serialization.json.JsonArray
        val assistants = wire.map { it.jsonObject }.filter { it["role"]?.jsonPrimitive?.content == "assistant" }
        assertEquals("one assistant turn", 1, assistants.size)
        assertEquals(2, assistants.single()["tool_calls"]!!.jsonArray.size)
        val replayedDetails = assistants.single()["reasoning_details"]!!.jsonArray.map { it.toString() }
        assertEquals("all three details, each once, in arrival order", 3, replayedDetails.distinct().size)
        assertTrue(replayedDetails[2].contains("sig-b"))
    }

    @Test
    fun `text between a call's argument chunks neither closes the call nor joins earlier text`() {
        // A cumulative dialect re-sends the whole arguments object; text arriving between two
        // sends used to close the call, so the second send was appended instead of replacing.
        val decoder = ChatCompletionsStreamDecoder()
        val chunks = decoder.accept(deltaEvent("""{"content":"Checking."}""")).chunks +
            decoder.accept(deltaEvent("""{"tool_calls":[${call(0, "call_1", "Bak")}]}""")).chunks +
            decoder.accept(deltaEvent("""{"content":"Still checking."}""")).chunks +
            decoder.accept(deltaEvent("""{"tool_calls":[{"index":0,"function":{"arguments":"{\"city\":\"Baku\"}"}}]}""")).chunks +
            decoder.accept(SseEvent(data = """{"id":"c1","choices":[{"delta":{},"finish_reason":"tool_calls"}]}""")).chunks +
            decoder.accept(SseEvent(data = "[DONE]")).chunks

        assertEquals("the call is opened once", 1, chunks.count { it is StreamChunk.ToolCallStart })
        assertEquals("and closed once, at the end", 1, chunks.count { it is StreamChunk.ToolCallEnd })
        val reply = replayed(chunks)
        assertEquals("""{"city":"Baku"}""", reply.parts.filterIsInstance<UIMessagePart.Tool>().single().input)
        assertEquals(
            "text after the call is a new part after it",
            listOf("Checking.", "tool", "Still checking."),
            reply.parts.map { (it as? UIMessagePart.Text)?.text ?: "tool" },
        )
    }

    @Test
    fun `each reasoning part carries only its own details`() {
        // Reasoning, an answer, then more reasoning: the second part used to carry the first
        // part's details again.
        val decoder = ChatCompletionsStreamDecoder()
        val chunks = decoder.accept(deltaEvent("""{"reasoning":"First.","reasoning_details":[${detail(0, "\"type\":\"reasoning.text\",\"text\":\"First.\"")}]}""")).chunks +
            decoder.accept(deltaEvent("""{"content":"Partly. "}""")).chunks +
            decoder.accept(deltaEvent("""{"reasoning":"Second.","reasoning_details":[${detail(1, "\"type\":\"reasoning.text\",\"text\":\"Second.\"")}]}""")).chunks +
            decoder.accept(SseEvent(data = """{"id":"c1","choices":[{"delta":{},"finish_reason":"stop"}]}""")).chunks +
            decoder.accept(SseEvent(data = "[DONE]")).chunks

        val parts = replayed(chunks).parts.filterIsInstance<UIMessagePart.Reasoning>()
        assertEquals(2, parts.size)
        assertEquals(1, detailsOf(parts[0]).size)
        assertTrue(detailsOf(parts[0]).single().contains("First."))
        assertEquals(1, detailsOf(parts[1]).size)
        assertTrue(detailsOf(parts[1]).single().contains("Second."))
    }
}
