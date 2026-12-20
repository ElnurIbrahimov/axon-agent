package me.rerere.ai.provider.providers.claude

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.ClaudeReasoningMetadata
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toMetadata
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Claude's preserved thinking: a signed thinking block is bound to the conversation it was written
 * in, and a request that replays it after that conversation changed is refused with a 400 ("The
 * block is bound to a different conversation"). On Anthropic's own API the request asks for such a
 * block to be dropped instead (`block_binding`, behind its beta header); on any Claude-protocol host
 * the 400 is answered once more without the replayed thinking.
 */
class ClaudeThinkingBindingTest {

    private class Sent(val body: JsonObject, val beta: String?, val raw: String)

    /** A client whose server gives [answers] in turn (status to body) and records what it was sent. */
    private fun client(sent: MutableList<Sent>, vararg answers: Pair<Int, String>): OkHttpClient {
        var next = 0
        return OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val buffer = Buffer()
            request.body?.writeTo(buffer)
            val raw = buffer.readUtf8()
            sent += Sent(json.parseToJsonElement(raw).jsonObject, request.header("anthropic-beta"), raw)
            val (code, body) = answers[minOf(next++, answers.lastIndex)]
            val type = if (body.startsWith("event:")) "text/event-stream" else "application/json"
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code)
                .message(if (code == 200) "OK" else "Bad Request")
                .body(body.toResponseBody(type.toMediaType()))
                .build()
        }.build()
    }

    private val firstParty = ProviderSetting.Claude(apiKey = "sk-test", baseUrl = "https://api.anthropic.com/v1")
    private val miniMax = ProviderSetting.Claude(apiKey = "sk-test", baseUrl = "https://api.minimax.io/anthropic/v1")

    private fun model(id: String) = Model(modelId = id, abilities = listOf(ModelAbility.REASONING, ModelAbility.TOOL))

    private fun params(
        modelId: String = "claude-opus-5-5",
        level: ReasoningLevel = ReasoningLevel.HIGH,
        headers: List<CustomHeader> = emptyList(),
    ) = TextGenerationParams(model = model(modelId), reasoningLevel = level, customHeaders = headers)

    /** A finished turn whose signed thinking is replayed, then a new question. */
    private val history = listOf(
        UIMessage.user("What is in the notes file?"),
        UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Reasoning(
                    reasoning = "The file holds his notes.",
                    metadata = ClaudeReasoningMetadata(signature = "sig-1").toMetadata(),
                ),
                UIMessagePart.Text("It holds your notes."),
            ),
        ),
        UIMessage.user("And the second file?"),
    )

    private val okJson = """{"id":"msg_1","model":"claude-opus-5-5","content":[{"type":"text","text":"ok"}],""" +
        """"stop_reason":"end_turn","usage":{"input_tokens":3,"output_tokens":1}}"""

    private val okStream = listOf(
        "message_start" to """{"type":"message_start","message":{"id":"msg_1","model":"claude-opus-5-5","usage":{"input_tokens":3,"output_tokens":0}}}""",
        "content_block_start" to """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""",
        "content_block_delta" to """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"ok"}}""",
        "content_block_stop" to """{"type":"content_block_stop","index":0}""",
        "message_delta" to """{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":1}}""",
        "message_stop" to """{"type":"message_stop"}""",
    ).joinToString("") { (event, data) -> "event: $event\ndata: $data\n\n" }

    private val boundError = """{"type":"error","error":{"type":"invalid_request_error","message":""" +
        """"messages.1.content.0: Invalid `signature` in `thinking` block. The block is bound to a different conversation. """ +
        """Remove the block, or set `thinking.block_binding.prefix_mismatch_behavior` to \"drop_block\". That setting """ +
        """requires the `thinking-binding-controls-2026-08-01` value in the `anthropic-beta` header."}}"""

    private val otherError = """{"type":"error","error":{"type":"invalid_request_error","message":"messages: text content blocks must be non-empty"}}"""

    private fun JsonObject.thinking(): JsonObject? = this["thinking"] as? JsonObject

    private fun JsonObject.binding(): String? =
        (thinking()?.get("block_binding") as? JsonObject)?.get("prefix_mismatch_behavior")?.jsonPrimitive?.contentOrNull

    /** Every content block type the request's messages replay. */
    private fun JsonObject.blockTypes(): List<String> = this["messages"]!!.jsonArray.flatMap { message ->
        (message.jsonObject["content"] as? JsonArray).orEmpty().mapNotNull {
            it.jsonObject["type"]?.jsonPrimitive?.contentOrNull
        }
    }

    @Test
    fun `adaptive thinking on Anthropic's API asks for drop_block under its beta`() {
        val sent = mutableListOf<Sent>()
        runBlocking {
            ClaudeProvider(client(sent, 200 to okJson)).generateText(
                firstParty,
                history,
                params(headers = listOf(CustomHeader("anthropic-beta", "files-api-2025-04-14"))),
            )
        }
        val request = sent.single()
        assertEquals("adaptive", request.body.thinking()?.get("type")?.jsonPrimitive?.contentOrNull)
        assertEquals("drop_block", request.body.binding())
        assertEquals("the beta the custom header named stays", "files-api-2025-04-14,thinking-binding-controls-2026-08-01", request.beta)
    }

    @Test
    fun `another Anthropic-shaped host never gets the binding or its beta`() {
        val sent = mutableListOf<Sent>()
        runBlocking { ClaudeProvider(client(sent, 200 to okJson)).generateText(miniMax, history, params()) }
        val request = sent.single()
        assertNull(request.body.binding())
        assertNull(request.beta)
    }

    @Test
    fun `thinking that is not adaptive never gets the binding`() {
        // Sonnet 5.5 turns thinking off with between_tools, which rejects block_binding; Haiku 4.5
        // thinks with a budget, which rejects it too.
        for (case in listOf(params("claude-sonnet-5-5", ReasoningLevel.OFF), params("claude-haiku-4-5", ReasoningLevel.HIGH))) {
            val sent = mutableListOf<Sent>()
            runBlocking { ClaudeProvider(client(sent, 200 to okJson)).generateText(firstParty, history, case) }
            val request = sent.single()
            assertTrue(case.model.modelId, request.body.thinking()?.get("type")?.jsonPrimitive?.contentOrNull != "adaptive")
            assertNull(case.model.modelId, request.body.binding())
            assertNull(case.model.modelId, request.beta)
        }
    }

    @Test
    fun `a model that always thinks is bound even with thinking switched off`() {
        // Opus 5.5 cannot stop thinking: left out, thinking runs adaptive anyway, so it is sent so.
        val sent = mutableListOf<Sent>()
        runBlocking {
            ClaudeProvider(client(sent, 200 to okJson)).generateText(firstParty, history, params(level = ReasoningLevel.OFF))
        }
        val request = sent.single()
        assertEquals("adaptive", request.body.thinking()?.get("type")?.jsonPrimitive?.contentOrNull)
        assertEquals("drop_block", request.body.binding())
        assertEquals("thinking-binding-controls-2026-08-01", request.beta)
    }

    @Test
    fun `a stream refused for bound thinking is sent once more without the replayed thinking`() {
        val sent = mutableListOf<Sent>()
        val chunks = runBlocking {
            ClaudeProvider(client(sent, 400 to boundError, 200 to okStream)).streamText(miniMax, history, params()).toList()
        }
        assertEquals(2, sent.size)
        assertTrue("the first request replayed the thinking", "thinking" in sent[0].body.blockTypes())
        assertTrue("the retry replays none", sent[1].body.blockTypes().none { it == "thinking" || it == "redacted_thinking" })
        assertEquals("ok", chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text })
    }

    @Test
    fun `a reply refused for bound thinking is sent once more without the replayed thinking`() {
        val sent = mutableListOf<Sent>()
        val result = runBlocking {
            ClaudeProvider(client(sent, 400 to boundError, 200 to okJson)).generateText(miniMax, history, params())
        }
        assertEquals(2, sent.size)
        assertTrue("thinking" in sent[0].body.blockTypes())
        assertTrue(sent[1].body.blockTypes().none { it == "thinking" })
        assertEquals("ok", result.message.toText())
    }

    @Test
    fun `another 400 is not retried and a second bound refusal is not retried again`() {
        val other = mutableListOf<Sent>()
        val otherFailure = assertThrows(HttpException::class.java) {
            runBlocking { ClaudeProvider(client(other, 400 to otherError)).streamText(miniMax, history, params()).toList() }
        }
        assertEquals(400, otherFailure.statusCode)
        assertEquals(1, other.size)

        val twice = mutableListOf<Sent>()
        assertThrows(HttpException::class.java) {
            runBlocking { ClaudeProvider(client(twice, 400 to boundError)).streamText(miniMax, history, params()).toList() }
        }
        assertEquals("one retry, then the failure stands", 2, twice.size)
    }

    /** A tool loop in progress: the step's signed thinking, then its call and result. */
    private val midLoop = listOf(
        UIMessage.user("Read the notes file"),
        UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Reasoning(
                    reasoning = "Read it first.",
                    metadata = ClaudeReasoningMetadata(signature = "sig-loop").toMetadata(),
                ),
                UIMessagePart.Tool(
                    toolCallId = "toolu_1",
                    toolName = "read_note",
                    input = "{}",
                    output = listOf(UIMessagePart.Text("his notes")),
                ),
            ),
        ),
    )

    private fun JsonObject.effort(): String? =
        (this["output_config"] as? JsonObject)?.get("effort")?.jsonPrimitive?.contentOrNull

    @Test
    fun `the retry without refused thinking keeps the thinking it asked for`() {
        // The tool step now carries no thinking, but not because another provider wrote it: the
        // retry used to go out with thinking off and the lowest effort.
        val sent = mutableListOf<Sent>()
        runBlocking {
            ClaudeProvider(client(sent, 400 to boundError, 200 to okStream)).streamText(miniMax, midLoop, params()).toList()
        }
        assertEquals(2, sent.size)
        assertTrue(sent[1].body.blockTypes().none { it == "thinking" })
        assertEquals("adaptive", sent[1].body.thinking()?.get("type")?.jsonPrimitive?.contentOrNull)
        assertEquals("high", sent[1].body.effort())
    }

    @Test
    fun `thinking refused once stays out of later requests instead of being refused again`() {
        val sent = mutableListOf<Sent>()
        val provider = ClaudeProvider(client(sent, 400 to boundError, 200 to okStream, 200 to okJson))
        runBlocking { provider.streamText(miniMax, midLoop, params()).toList() }
        // The next request of the chat replays the same stored reply.
        runBlocking { provider.generateText(miniMax, midLoop + UIMessage.user("And the second file?"), params()) }

        assertEquals("one refusal, one retry, then the next request goes through", 3, sent.size)
        assertTrue(sent[2].body.blockTypes().none { it == "thinking" })
        assertEquals("high", sent[2].body.effort())
    }

    @Test
    fun `input transformations are counted by type and reason`() {
        val entries = json.parseToJsonElement(
            """[{"type":"thinking_dropped","path":"messages.1.content.0","reason":"prefix_binding_mismatch"},""" +
                """{"type":"thinking_dropped","path":"messages.3.content.0","reason":"prefix_binding_mismatch"},""" +
                """{"type":"thinking_dropped","path":"messages.5.content.0","reason":"model_binding_mismatch"}]""",
        )
        assertEquals(
            "thinking_dropped/prefix_binding_mismatch=2, thinking_dropped/model_binding_mismatch=1",
            claudeInputTransformationsSummary(entries),
        )
        assertNull(claudeInputTransformationsSummary(JsonArray(emptyList())))
        assertNull(claudeInputTransformationsSummary(null))
    }

    /** Anthropic's 400 for the field from an account, model or endpoint without its beta. */
    private val bindingRefusal = """{"type":"error","error":{"type":"invalid_request_error","message":""" +
        """"thinking.adaptive.block_binding: Extra inputs are not permitted"}}"""

    /** The same kind of 400, naming another field. */
    private val otherFieldRefusal = """{"type":"error","error":{"type":"invalid_request_error","message":""" +
        """"tools.0.custom.eager_input_streaming: Extra inputs are not permitted"}}"""

    /** [this] without `thinking.block_binding`, its keys in the same order. */
    private fun JsonObject.unbound(): JsonObject {
        val thinking = thinking() ?: return this
        return JsonObject(this + ("thinking" to JsonObject(thinking - "block_binding")))
    }

    private fun JsonObject.encoded(): String = json.encodeToString(JsonObject.serializer(), this)

    @Test
    fun `a stream refused for the binding field goes once more without it and later requests leave it out`() {
        val sent = mutableListOf<Sent>()
        val provider = ClaudeProvider(client(sent, 400 to bindingRefusal, 200 to okStream))
        val chunks = runBlocking { provider.streamText(firstParty, history, params()).toList() }
        assertEquals("ok", chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text })
        // The chat's next request; then the same provider with another model, and another provider.
        runBlocking { provider.streamText(firstParty, history, params()).toList() }
        runBlocking { provider.streamText(firstParty, history, params("claude-opus-5")).toList() }
        val another = ProviderSetting.Claude(apiKey = "sk-test", baseUrl = "https://api.anthropic.com/v1")
        runBlocking { provider.streamText(another, history, params()).toList() }

        assertEquals("one refusal, one retry, then three requests", 5, sent.size)
        assertEquals("drop_block", sent[0].body.binding())
        assertEquals("the retry is the same request without the field", sent[0].body.unbound().encoded(), sent[1].raw)
        assertNull("and without its beta", sent[1].beta)
        assertNull("this model's next request leaves it out", sent[2].body.binding())
        assertNull(sent[2].beta)
        assertEquals("another model still asks for it", "drop_block", sent[3].body.binding())
        assertEquals("another provider still asks for it", "drop_block", sent[4].body.binding())
    }

    @Test
    fun `a reply refused for the binding field goes once more without it and later requests leave it out`() {
        val sent = mutableListOf<Sent>()
        val provider = ClaudeProvider(client(sent, 400 to bindingRefusal, 200 to okJson))
        val result = runBlocking { provider.generateText(firstParty, history, params()) }
        assertEquals("ok", result.message.toText())
        runBlocking { provider.generateText(firstParty, history, params()) }

        assertEquals("one refusal, one retry, then the next request", 3, sent.size)
        assertEquals("drop_block", sent[0].body.binding())
        assertEquals("the retry is the same request without the field", sent[0].body.unbound().encoded(), sent[1].raw)
        assertNull(sent[1].beta)
        assertNull("the next request leaves it out", sent[2].body.binding())
        assertNull(sent[2].beta)
    }

    @Test
    fun `a 400 naming another field is not retried and the field stays`() {
        val sent = mutableListOf<Sent>()
        val provider = ClaudeProvider(client(sent, 400 to otherFieldRefusal, 400 to otherFieldRefusal, 200 to okJson))
        val streamed = assertThrows(HttpException::class.java) {
            runBlocking { provider.streamText(firstParty, history, params()).toList() }
        }
        assertEquals(400, streamed.statusCode)
        assertThrows(HttpException::class.java) {
            runBlocking { provider.generateText(firstParty, history, params()) }
        }
        runBlocking { provider.generateText(firstParty, history, params()) }

        assertEquals("one request each: no retry", 3, sent.size)
        assertTrue("every request asked for the binding", sent.all { it.body.binding() == "drop_block" })
    }

    @Test
    fun `an accepted request goes out byte for byte as before`() {
        val plain = ProviderSetting.Claude(apiKey = "sk-test", baseUrl = "https://api.anthropic.com/v1", promptCaching = false)
        val sent = mutableListOf<Sent>()
        val provider = ClaudeProvider(client(sent, 200 to okStream, 200 to okJson))
        runBlocking { provider.streamText(plain, listOf(UIMessage.user("Hi")), params()).toList() }
        runBlocking { provider.generateText(plain, listOf(UIMessage.user("Hi")), params()) }

        fun expected(stream: Boolean) =
            """{"model":"claude-opus-5-5","messages":[{"role":"user","content":[{"type":"text","text":"Hi"}]}],""" +
                """"max_tokens":16000,"stream":$stream,""" +
                """"thinking":{"type":"adaptive","display":"summarized","block_binding":{"prefix_mismatch_behavior":"drop_block"}},""" +
                """"output_config":{"effort":"high"}}"""
        assertEquals(expected(stream = true), sent[0].raw)
        assertEquals(expected(stream = false), sent[1].raw)
        assertEquals(listOf(CLAUDE_THINKING_BINDING_BETA, CLAUDE_THINKING_BINDING_BETA), sent.map { it.beta })
    }

    @Test
    fun `only a 400 about the binding field or its beta counts as refusing them`() {
        assertTrue(isClaudeBlockBindingRejection(400, bindingRefusal))
        assertTrue(
            isClaudeBlockBindingRejection(
                400,
                """{"type":"error","error":{"type":"invalid_request_error","message":""" +
                    """"Unexpected value(s) `thinking-binding-controls-2026-08-01` for the `anthropic-beta` header."}}""",
            ),
        )
        assertTrue(isClaudeBlockBindingRejection(400, """{"error":{"message":"anthropic-beta: a value in this header is not supported"}}"""))
        assertFalse("the binding check itself keeps its own retry", isClaudeBlockBindingRejection(400, boundError))
        assertFalse(isClaudeBlockBindingRejection(400, otherFieldRefusal))
        assertFalse(isClaudeBlockBindingRejection(400, otherError))
        assertFalse(isClaudeBlockBindingRejection(500, bindingRefusal))
    }

    @Test
    fun `thinking bound to an earlier conversation still gets its retry after the field is refused`() {
        // The first turn of an existing chat after the update: its history changed under its
        // thinking, and the account refuses the field that would have dropped that thinking.
        val sent = mutableListOf<Sent>()
        val chunks = runBlocking {
            ClaudeProvider(client(sent, 400 to bindingRefusal, 400 to boundError, 200 to okStream))
                .streamText(firstParty, history, params()).toList()
        }
        assertEquals("ok", chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text })
        assertEquals(3, sent.size)
        assertNull(sent[1].body.binding())
        assertTrue("the retry without the field still replays the thinking", "thinking" in sent[1].body.blockTypes())
        assertTrue("the last request replays none", sent[2].body.blockTypes().none { it == "thinking" })
        assertNull(sent[2].body.binding())
    }
}
