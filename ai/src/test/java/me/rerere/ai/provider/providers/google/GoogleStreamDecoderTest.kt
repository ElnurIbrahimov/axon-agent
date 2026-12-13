package me.rerere.ai.provider.providers.google

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.stream.PromptBlockedException
import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.ui.GoogleThoughtMetadata
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.json
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression coverage for issue #48: [GoogleStreamDecoder] must carry a Gemini thought part's
 * `thoughtSignature` onto the emitted Reasoning metadata, or `GoogleProvider.addModelMessage`'s
 * `carriedSig` forwarding has nothing to copy onto the following functionCall part, and the
 * continuation request comes back `400: Function call is missing a thought_signature`.
 */
class GoogleStreamDecoderTest {

    private fun partsEvent(vararg parts: JsonObject): SseEvent {
        val payload = buildJsonObject {
            put("candidates", buildJsonArray {
                add(buildJsonObject {
                    put("content", buildJsonObject {
                        put("parts", buildJsonArray { parts.forEach { add(it) } })
                    })
                })
            })
        }
        return SseEvent(data = json.encodeToString(payload))
    }

    private fun accept(vararg parts: JsonObject): List<StreamChunk> {
        val decoder = GoogleStreamDecoder(responseId = "resp-1", model = "gemini-2.5-pro")
        return decoder.accept(partsEvent(*parts)).chunks
    }

    @Test
    fun `two images streamed in separate events stay two images`() {
        val decoder = GoogleStreamDecoder(responseId = "resp-1", model = "gemini-2.5-flash-image")
        val image = { data: String ->
            buildJsonObject { put("inlineData", buildJsonObject { put("mimeType", "image/png"); put("data", data) }) }
        }
        val chunks = listOf("AAAA", "BBBB").flatMap { decoder.accept(partsEvent(image(it))).chunks }

        val starts = chunks.filterIsInstance<StreamChunk.ImageStart>()
        assertEquals(2, starts.map { it.id }.distinct().size)
        val byImage = chunks.filterIsInstance<StreamChunk.ImageDelta>().groupBy { it.id }.mapValues { (_, d) -> d.joinToString("") { it.data } }
        assertEquals(listOf("AAAA", "BBBB"), starts.map { byImage[it.id] })
    }

    @Test
    fun `thought part with signature carries thoughtSignature on reasoning metadata`() {
        val chunks = accept(
            buildJsonObject {
                put("text", "pondering")
                put("thought", true)
                put("thoughtSignature", "sig-abc")
            }
        )

        val start = chunks.filterIsInstance<StreamChunk.ReasoningStart>().single()
        val delta = chunks.filterIsInstance<StreamChunk.ReasoningDelta>().single()
        assertEquals("sig-abc", start.metadata?.let(::decodeSignature))
        assertEquals("sig-abc", delta.metadata?.let(::decodeSignature))
        assertEquals("pondering", delta.text)
    }

    @Test
    fun `thought part without signature still yields null metadata`() {
        val chunks = accept(
            buildJsonObject {
                put("text", "pondering")
                put("thought", true)
            }
        )

        val delta = chunks.filterIsInstance<StreamChunk.ReasoningDelta>().single()
        assertNull(delta.metadata)
    }

    @Test
    fun `signature-only thought part with empty text still emits reasoning chunks`() {
        val chunks = accept(
            buildJsonObject {
                put("text", "")
                put("thought", true)
                put("thoughtSignature", "sig-empty-text")
            }
        )

        val start = chunks.filterIsInstance<StreamChunk.ReasoningStart>().single()
        val delta = chunks.filterIsInstance<StreamChunk.ReasoningDelta>().single()
        assertEquals("sig-empty-text", start.metadata?.let(::decodeSignature))
        assertEquals("sig-empty-text", delta.metadata?.let(::decodeSignature))
        assertEquals("", delta.text)
    }

    private fun decodeSignature(metadata: JsonObject) =
        json.decodeFromJsonElement<GoogleThoughtMetadata>(metadata).thoughtSignature

    @Test
    fun `a signature on the thought part survives into the serialized functionCall`() {
        val decoder = GoogleStreamDecoder(responseId = "resp-e2e", model = "gemini-2.5-pro")
        val thoughtChunks = decoder.accept(
            partsEvent(
                buildJsonObject {
                    put("text", "thinking")
                    put("thought", true)
                    put("thoughtSignature", "sig-e2e")
                }
            )
        ).chunks
        val toolChunks = decoder.accept(
            partsEvent(
                buildJsonObject {
                    put("functionCall", buildJsonObject {
                        put("name", "search")
                        put("args", buildJsonObject { put("q", "x") })
                    })
                }
            )
        ).chunks

        var messages = listOf(UIMessage.user("find x"), UIMessage(role = MessageRole.ASSISTANT, parts = emptyList()))
        val handler = StreamChunkHandler()
        (thoughtChunks + toolChunks).forEach { chunk -> messages = handler.handle(messages, chunk) }

        // Serialization only treats a Tool part as a functionCall once it has been executed
        // (UIMessagePart.Tool.isExecuted == output.isNotEmpty()); mirror what the app does after
        // running the tool, so this test exercises the same grouping the real continuation
        // request goes through.
        val assistant = messages.last()
        messages = messages.dropLast(1) + assistant.copy(parts = assistant.parts.map { part ->
            if (part is UIMessagePart.Tool) part.copy(output = listOf(UIMessagePart.Text("result"))) else part
        })

        val provider = GoogleProvider(OkHttpClient())
        val model = Model(modelId = "gemini-2.5-pro", displayName = "Gemini 2.5 Pro")
        val requestBody = provider.buildCompletionRequestBody(messages, TextGenerationParams(model = model))

        val functionCallParts = requestBody["contents"]!!.jsonArray
            .flatMap { it.jsonObject["parts"]!!.jsonArray }
            .filter { it.jsonObject.containsKey("functionCall") }
        val functionCall = functionCallParts.single().jsonObject
        assertEquals("sig-e2e", functionCall["thoughtSignature"]?.jsonPrimitive?.contentOrNull)
    }

    @Test
    fun `arguments arriving for an id-less call that had none keep its tool id`() {
        // An empty-args event followed by the arguments is one call: `{}` carries nothing that
        // could make it a separate one. (A call that EXTENDS earlier arguments is a separate
        // call - see the "stay separate" test below.)
        val decoder = GoogleStreamDecoder(responseId = "resp-1", model = "gemini-2.5-pro")

        val first = decoder.accept(
            partsEvent(
                buildJsonObject {
                    put("functionCall", buildJsonObject {
                        put("name", "search")
                        put("args", buildJsonObject { })
                    })
                }
            )
        ).chunks
        val second = decoder.accept(
            partsEvent(
                buildJsonObject {
                    put("functionCall", buildJsonObject {
                        put("name", "search")
                        put("args", buildJsonObject { put("q", "kafka") })
                    })
                }
            )
        ).chunks

        val start = first.filterIsInstance<StreamChunk.ToolCallStart>().single()
        val firstDelta = first.filterIsInstance<StreamChunk.ToolCallDelta>().single()
        // Same logical call: the second event must not open a second call, and its args
        // delta must route to the same tool id as the first.
        assertEquals(emptyList<StreamChunk.ToolCallStart>(), second.filterIsInstance<StreamChunk.ToolCallStart>())
        val secondDelta = second.filterIsInstance<StreamChunk.ToolCallDelta>().single()
        assertEquals(start.id, firstDelta.id)
        assertEquals(start.id, secondDelta.id)

        // Handler-side accumulation must yield the LATEST complete payload, not a
        // concatenation of both sends (which no parser accepts).
        val handler = StreamChunkHandler(Model(modelId = "gemini-2.5-pro"))
        var messages = listOf(UIMessage.user("hi"))
        (first + second).forEach { chunk -> messages = handler.handle(messages, chunk) }
        val tool = messages.last().parts.filterIsInstance<UIMessagePart.Tool>().single()
        assertEquals("{\"q\":\"kafka\"}", tool.input)
        assertEquals("kafka", json.parseToJsonElement(tool.input).jsonObject["q"]?.jsonPrimitive?.contentOrNull)
    }

    private fun idLessCall(name: String, args: JsonObject) = buildJsonObject {
        put("functionCall", buildJsonObject {
            put("name", name)
            put("args", args)
        })
    }

    @Test
    fun `id-less calls from two responses never share an id`() {
        // Every agent step is a new response, and every step streams into the SAME assistant
        // message. An id that restarts per response made step 2's call reuse step 1's id.
        val step1 = GoogleStreamDecoder(responseId = "resp-1", model = "gemini-2.5-pro")
        val step2 = GoogleStreamDecoder(responseId = "resp-2", model = "gemini-2.5-pro")
        val a = step1.accept(partsEvent(idLessCall("search_web", buildJsonObject { put("q", "a") })))
            .chunks.filterIsInstance<StreamChunk.ToolCallStart>().single()
        val b = step2.accept(partsEvent(idLessCall("search_web", buildJsonObject { put("q", "b") })))
            .chunks.filterIsInstance<StreamChunk.ToolCallStart>().single()
        assertTrue("ids must differ across responses: ${a.id} vs ${b.id}", a.id != b.id)
    }

    @Test
    fun `id-less parallel calls whose arguments extend each other stay separate`() {
        // The recorded gemini-tool trace sends one complete functionCall per event. A query that
        // happens to extend another query is a second search, not a fragment of the first.
        val decoder = GoogleStreamDecoder(responseId = "resp-1", model = "gemini-2.5-pro")
        val first = decoder.accept(partsEvent(idLessCall("search_web", buildJsonObject { put("q", "Tokyo hotels") })))
        val second = decoder.accept(partsEvent(idLessCall("search_web", buildJsonObject { put("q", "Tokyo hotels Shibuya") })))
        val starts = (first.chunks + second.chunks).filterIsInstance<StreamChunk.ToolCallStart>()
        assertEquals(2, starts.size)
        assertTrue(starts[0].id != starts[1].id)
    }

    @Test
    fun `a second step's id-less call opens a new tool part instead of merging into the executed one`() {
        val handler = StreamChunkHandler(Model(modelId = "gemini-2.5-pro"))
        var messages = listOf(UIMessage.user("search twice"))
        val step1 = GoogleStreamDecoder(responseId = "resp-1", model = "gemini-2.5-pro")
        step1.accept(partsEvent(idLessCall("search_web", buildJsonObject { put("q", "first") })))
            .chunks.forEach { messages = handler.handle(messages, it) }
        // The loop executes the call and keeps the same assistant message for the next step.
        val assistant = messages.last()
        messages = messages.dropLast(1) + assistant.copy(parts = assistant.parts.map { part ->
            if (part is UIMessagePart.Tool) part.copy(output = listOf(UIMessagePart.Text("result"))) else part
        })

        val step2 = GoogleStreamDecoder(responseId = "resp-2", model = "gemini-2.5-pro")
        step2.accept(partsEvent(idLessCall("search_web", buildJsonObject { put("q", "second") })))
            .chunks.forEach { messages = handler.handle(messages, it) }

        val tools = messages.last().parts.filterIsInstance<UIMessagePart.Tool>()
        assertEquals(2, tools.size)
        assertEquals("{\"q\":\"first\"}", tools[0].input)
        assertTrue("step 1 keeps its output", tools[0].isExecuted)
        assertEquals("{\"q\":\"second\"}", tools[1].input)
        assertTrue("step 2's call is waiting to run", !tools[1].isExecuted)
    }

    @Test
    fun `output-side block surfaces as a typed ContentBlockedException`() {
        // deep-10 C15 - a candidate with a block-type finishReason used to end as an empty
        // "successful" stream; it must surface as a typed, retry-suppressed failure.
        val decoder = GoogleStreamDecoder(responseId = "resp-1", model = "gemini-2.5-pro")
        val event = SseEvent(data = """{"candidates":[{"finishReason":"SAFETY"}]}""")
        val failure = assertThrows(
            me.rerere.ai.provider.stream.ContentBlockedException::class.java,
        ) { decoder.accept(event) }
        assertEquals("SAFETY", failure.reason)
    }

    @Test
    fun `prompt feedback block surfaces as a typed PromptBlockedException`() {
        // deep-10 02 - a blockReason used to surface as a bare IllegalStateException that
        // the retry loop classified as retryable, burning retries on a deterministic refusal.
        val decoder = GoogleStreamDecoder(responseId = "resp-1", model = "gemini-2.5-pro")
        val event = SseEvent(data = """{"promptFeedback":{"blockReason":"SAFETY"}}""")
        val failure = assertThrows(PromptBlockedException::class.java) { decoder.accept(event) }
        assertEquals("SAFETY", failure.reason)
    }

    @Test
    fun `events without prompt feedback still decode normally`() {
        val chunks = accept(buildJsonObject { put("text", "fine") })
        assertEquals("fine", chunks.filterIsInstance<StreamChunk.TextDelta>().single().text)
    }

    @Test
    fun `a 200 error envelope surfaces as a typed http failure`() {
        // deep-10 D3-M1 - Gemini can answer 200 with an error object; the old path dropped it
        // as "no candidates" and failed later with a generic closed-before-terminal.
        val decoder = GoogleStreamDecoder(responseId = "r", model = "gemini")
        val quota = SseEvent(
            data = """{"error":{"code":429,"status":"RESOURCE_EXHAUSTED","message":"Quota exceeded for quota metric 'GenerateContent'"}}""",
        )
        val thrown = assertThrows(me.rerere.ai.util.HttpException::class.java) {
            decoder.accept(quota)
        }
        assertEquals(429, thrown.statusCode)
        assertTrue(thrown.message!!.contains("Quota"))

        val invalid = SseEvent(
            data = """{"error":{"status":"INVALID_ARGUMENT","message":"bad key"}}""",
        )
        assertEquals(
            400,
            assertThrows(me.rerere.ai.util.HttpException::class.java) {
                GoogleStreamDecoder(responseId = "r", model = "gemini").accept(invalid)
            }.statusCode,
        )
    }

    @Test
    fun `a text turn's signature on a final empty part stays with the text`() {
        // Gemini puts a text turn's thoughtSignature on a last part whose text is empty; that part
        // used to be dropped, so the signature was never sent back.
        val decoder = GoogleStreamDecoder(responseId = "resp-1", model = "gemini-3-pro")
        val chunks = decoder.accept(partsEvent(buildJsonObject { put("text", "The answer is 4.") })).chunks +
            decoder.accept(partsEvent(buildJsonObject { put("text", ""); put("thoughtSignature", "sig-text") })).chunks +
            decoder.onClosed()

        var messages = listOf(UIMessage.user("2+2?"))
        val handler = StreamChunkHandler(Model(modelId = "gemini-3-pro"))
        chunks.forEach { messages = handler.handle(messages, it) }

        val text = messages.last().parts.filterIsInstance<UIMessagePart.Text>().single()
        assertEquals("The answer is 4.", text.text)
        assertEquals(
            "sig-text",
            text.metadata?.let { json.decodeFromJsonElement<GoogleThoughtMetadata>(it) }?.thoughtSignature,
        )
    }

    @Test
    fun `a malformed function call fails the step instead of ending it`() {
        // MALFORMED_FUNCTION_CALL / UNEXPECTED_TOOL_CALL lose the call the model meant to make:
        // ending the turn as done (or retrying it as an "empty stream") hid that.
        for (reason in listOf("MALFORMED_FUNCTION_CALL", "UNEXPECTED_TOOL_CALL")) {
            val decoder = GoogleStreamDecoder(responseId = "resp-1", model = "gemini-3-pro")
            decoder.accept(partsEvent(buildJsonObject { put("text", "Let me check.") }))
            decoder.accept(SseEvent(data = """{"candidates":[{"finishReason":"$reason"}]}"""))
            val failure = assertThrows(me.rerere.ai.provider.stream.ProviderInterruptedException::class.java) {
                decoder.onClosed()
            }
            assertTrue(failure.message!!, failure.message!!.contains(reason))
        }
    }

    @Test
    fun `a normal stop still ends the step`() {
        val decoder = GoogleStreamDecoder(responseId = "resp-1", model = "gemini-3-pro")
        decoder.accept(SseEvent(data = """{"candidates":[{"content":{"parts":[{"text":"done"}]},"finishReason":"STOP"}]}"""))
        assertEquals("STOP", decoder.onClosed().filterIsInstance<StreamChunk.Finish>().single().finishReason)
    }
}
