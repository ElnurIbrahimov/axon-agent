package me.rerere.llamacpp

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class LlamaCppProviderTest {

    /** Streams a fixed reply so the provider's chunking is testable without native code. */
    private class ScriptedNative(private val pieces: List<String>) : LlamaCppNative by NoopNative() {
        override fun generate(
            ctxHandle: Long, modelHandle: Long, appliedTemplateJson: String, maxTokens: Int,
            onProgress: (done: Int, total: Int) -> Unit, onStats: (GenerationStats) -> Unit,
            onPiece: (String) -> Boolean,
        ): GenerationStop {
            for (piece in pieces) {
                if (!onPiece(piece)) return GenerationStop.STOPPED
            }
            return GenerationStop.END
        }
        // Mirrors llama.cpp: each parse restates the whole message so far.
        override fun parseChat(text: String, isPartial: Boolean, parser: String): String =
            """{"role":"assistant","content":"$text","reasoning_content":"","tool_calls":[]}"""
    }

    /** Like [ScriptedNative], but counts [loadModel] calls so a test can prove a repeat
     *  [LlamaCppProvider.ensureLoaded] for the same path does not touch native code again. */
    private class CountingNative : LlamaCppNative by NoopNative() {
        var loadModelCallCount = 0
            private set

        override fun loadModel(path: String, onProgress: (Float) -> Unit): Long {
            loadModelCallCount++
            return 1L
        }
        override fun generate(
            ctxHandle: Long, modelHandle: Long, appliedTemplateJson: String, maxTokens: Int,
            onProgress: (done: Int, total: Int) -> Unit, onStats: (GenerationStats) -> Unit,
            onPiece: (String) -> Boolean,
        ): GenerationStop {
            onPiece("ok")
            return GenerationStop.END
        }
        override fun parseChat(text: String, isPartial: Boolean, parser: String): String =
            """{"role":"assistant","content":"$text","reasoning_content":"","tool_calls":[]}"""
    }

    @Test
    fun `streams incremental chunks for a plain reply`() = runBlocking {
        val runtime = LlamaCppRuntime(ScriptedNative(listOf("Hel", "lo", " world")))
        runtime.load("/tmp/m.gguf", emptyList(), 0, { 12_000_000_000L })

        val chunks = LlamaCppProvider.streamFromLoadedModel(
            runtime = runtime,
            messages = listOf(UIMessage.user("hi")),
            params = TextGenerationParams(model = Model(modelId = "test.gguf"), maxTokens = 64),
        ).toList()

        val combined = chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text }
        assertTrue("expected the full reply, got '$combined'", combined.contains("Hello world"))

        runtime.unload()
    }

    @Test
    fun `generateText returns the full reply, not just the last streamed chunk`() = runBlocking {
        val runtime = LlamaCppRuntime(ScriptedNative(listOf("Hel", "lo", " world")))
        runtime.load("/tmp/m.gguf", emptyList(), 0, { 12_000_000_000L })

        val result = LlamaCppProvider.generateFromLoadedModel(
            runtime = runtime,
            messages = listOf(UIMessage.user("hi")),
            params = TextGenerationParams(model = Model(modelId = "test.gguf"), maxTokens = 64),
        )

        val text = result.message.toText()
        assertTrue("expected the full reply, got '$text'", text.contains("Hello world"))

        runtime.unload()
    }

    /** Streams [pieces] and reports what they cost; its parser fails as llama.cpp fails a reply
     *  its template's format does not match: always on the final parse, and on the streaming ones
     *  too when [partialsFail]. */
    private class MismatchNative(
        private val pieces: List<String>,
        private val partialsFail: Boolean = false,
        /** Streaming parses of a reply longer than this fail too, as once a malformed call began. */
        private val partialsFailPast: Int = Int.MAX_VALUE,
    ) : LlamaCppNative by NoopNative() {
        override fun generate(
            ctxHandle: Long, modelHandle: Long, appliedTemplateJson: String, maxTokens: Int,
            onProgress: (done: Int, total: Int) -> Unit, onStats: (GenerationStats) -> Unit,
            onPiece: (String) -> Boolean,
        ): GenerationStop {
            for (piece in pieces) {
                if (!onPiece(piece)) return GenerationStop.STOPPED
            }
            onStats(GenerationStats(promptTokens = 40, reusedTokens = 0, promptMs = 100, decodedTokens = pieces.size, decodeMs = 50))
            return GenerationStop.END
        }

        override fun parseChat(text: String, isPartial: Boolean, parser: String): String {
            if (!isPartial || partialsFail || text.length > partialsFailPast) {
                throw RuntimeException("The model produced output that does not match the expected peg-native format")
            }
            return JSONObject().put("role", "assistant").put("content", text).toString()
        }
    }

    /** Streams with every piece parsed: the throttle's clock moves on between pieces, not during a parse. */
    private suspend fun streamParsingEveryPiece(runtime: LlamaCppRuntime, failures: MutableList<String>): List<StreamChunk> {
        var calls = 0
        return LlamaCppProvider.streamFromLoadedModel(
            runtime = runtime,
            messages = listOf(UIMessage.user("hi")),
            params = TextGenerationParams(model = Model(modelId = "test.gguf"), maxTokens = 64),
            clockMs = { (calls++ / 2) * 1_000L },
            onParseFailure = { message, _ -> failures += message },
        ).toList()
    }

    @Test
    fun `a final parse that fails keeps the reply as it streamed, and the reply still ends with its usage`() = runBlocking {
        val runtime = LlamaCppRuntime(MismatchNative(listOf("Hel", "lo", " world")))
        runtime.load("/tmp/m.gguf", emptyList(), 0, { 12_000_000_000L })
        val failures = mutableListOf<String>()

        val chunks = streamParsingEveryPiece(runtime, failures)

        assertEquals("Hello world", chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text })
        assertEquals("what it cost is still booked", 1, chunks.count { it is StreamChunk.Usage })
        assertTrue("and the reply ends, got ${chunks.last()}", chunks.last() is StreamChunk.Finish)
        assertEquals("the failure is logged once: $failures", 1, failures.size)
        runtime.unload()
    }

    @Test
    fun `what a reply wrote after its last parse that worked is kept as text`() = runBlocking {
        // "Hello" parses; from " <tool" on nothing does, the final parse included.
        val runtime = LlamaCppRuntime(MismatchNative(listOf("Hel", "lo", " <tool", "_call>{oops"), partialsFailPast = 5))
        runtime.load("/tmp/m.gguf", emptyList(), 0, { 12_000_000_000L })
        val failures = mutableListOf<String>()

        val chunks = streamParsingEveryPiece(runtime, failures)

        assertEquals("Hello <tool_call>{oops", chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text })
        assertEquals(1, chunks.count { it is StreamChunk.Usage })
        assertTrue(chunks.last() is StreamChunk.Finish)
        runtime.unload()
    }

    @Test
    fun `a reply no parse reads is kept as its text, and still ends`() = runBlocking {
        val runtime = LlamaCppRuntime(MismatchNative(listOf("<tool_call>", "{\"name\": oops"), partialsFail = true))
        runtime.load("/tmp/m.gguf", emptyList(), 0, { 12_000_000_000L })
        val failures = mutableListOf<String>()

        val chunks = streamParsingEveryPiece(runtime, failures)

        assertEquals("<tool_call>{\"name\": oops", chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text })
        assertTrue(chunks.none { it is StreamChunk.ToolCallStart })
        assertEquals(1, chunks.count { it is StreamChunk.Usage })
        assertTrue(chunks.last() is StreamChunk.Finish)
        assertEquals("one streaming failure and the final one, each logged once: $failures", 2, failures.size)
        runtime.unload()
    }

    @Test
    fun `streaming without a loaded model fails loudly`() = runBlocking {
        val runtime = LlamaCppRuntime(ScriptedNative(emptyList()))

        val error = runCatching {
            LlamaCppProvider.streamFromLoadedModel(
                runtime = runtime,
                messages = listOf(UIMessage.user("hi")),
                params = TextGenerationParams(model = Model(modelId = "test.gguf")),
            ).toList()
        }.exceptionOrNull()

        assertTrue("expected IllegalStateException, got $error", error is IllegalStateException)
    }

    /** Like [ScriptedNative], but records the request JSON handed to [applyTemplate], and
     *  how many times [loadModel] actually ran, so a test can check what the provider sent
     *  and whether it reloaded, without depending on native code. Every file measures as a
     *  model of [architecture] trained to [nCtxTrain]. */
    private class CapturingNative(
        nCtxTrain: Int,
        private val applied: String = "{}",
        private val stop: GenerationStop = GenerationStop.END,
        architecture: String = "llama",
    ) : LlamaCppNative by NoopNative(FakeModel(nCtxTrain = nCtxTrain, architecture = architecture)) {
        var capturedRequestJson: String? = null
            private set
        val capturedRequests = mutableListOf<String>()
        var loadModelCallCount = 0
            private set

        override fun loadModel(path: String, onProgress: (Float) -> Unit): Long {
            loadModelCallCount++
            return 1L
        }
        override fun applyTemplate(modelHandle: Long, requestJson: String): String {
            capturedRequestJson = requestJson
            capturedRequests += requestJson
            return applied
        }
        override fun generate(
            ctxHandle: Long, modelHandle: Long, appliedTemplateJson: String, maxTokens: Int,
            onProgress: (done: Int, total: Int) -> Unit, onStats: (GenerationStats) -> Unit,
            onPiece: (String) -> Boolean,
        ): GenerationStop {
            onPiece("ok")
            return stop
        }
        override fun parseChat(text: String, isPartial: Boolean, parser: String): String =
            """{"role":"assistant","content":"$text","reasoning_content":"","tool_calls":[]}"""
    }

    @Test
    fun `streamText trims history to the runtime's input budget before templating`() = runBlocking {
        // n_ctx_train pins the plan to the smallest ladder rung (4096), which caps
        // inputBudgetBytes() at about 7.6 KB - too small for the 200-turn history below, so
        // trimming must actually happen for the request to fit.
        val native = CapturingNative(nCtxTrain = 4096)
        val runtime = LlamaCppRuntime(native)
        runtime.load("/tmp/m.gguf", emptyList(), 0, { 12_000_000_000L })

        val longHistory = (1..200).map {
            UIMessage.user("turn number $it padded with extra text so each message has real weight")
        }
        val untrimmedBytes = ChatRequestMapper.toRequestJson(longHistory, emptyList()).toByteArray().size

        LlamaCppProvider.streamFromLoadedModel(
            runtime = runtime,
            messages = longHistory,
            params = TextGenerationParams(model = Model(modelId = "test.gguf"), maxTokens = 64),
        ).toList()

        val sentJson = native.capturedRequestJson
        assertTrue("applyTemplate must have been called", sentJson != null)
        val sentMessages = JSONObject(sentJson!!).getJSONArray("messages")

        assertTrue(
            "expected the request actually sent (${sentJson.length} bytes) to be smaller " +
                "than the untrimmed request ($untrimmedBytes bytes)",
            sentJson.length < untrimmedBytes,
        )
        assertTrue(
            "expected fewer messages to reach applyTemplate than were passed in",
            sentMessages.length() < longHistory.size,
        )
        assertEquals(
            "the newest turn must survive trimming",
            "turn number 200 padded with extra text so each message has real weight",
            sentMessages.getJSONObject(sentMessages.length() - 1).getString("content"),
        )

        runtime.unload()
    }

    @Test
    fun `streamText sends only the tools the context plan kept`() = runBlocking {
        val native = CapturingNative(nCtxTrain = 4096)
        val runtime = LlamaCppRuntime(native)
        val tools = TestTools.two()
        val declarations = ChatRequestMapper.toolDeclarations(tools)
        // Leave room for exactly the first tool, so the planner drops the second.
        val systemPromptBytes = ContextPlanner.inputByteBudget(4096) - declarations[0].jsonBytes
        runtime.load("/tmp/m.gguf", declarations, systemPromptBytes, { 12_000_000_000L })
        assertEquals(listOf("get_weather"), runtime.droppedToolNames())

        LlamaCppProvider.streamFromLoadedModel(
            runtime = runtime,
            messages = listOf(UIMessage.user("hi")),
            params = TextGenerationParams(model = Model(modelId = "test.gguf"), maxTokens = 64, tools = tools),
        ).toList()

        val sentTools = JSONObject(native.capturedRequestJson!!).getJSONArray("tools")
        assertEquals("a dropped tool must not reach the template", 1, sentTools.length())
        assertEquals("get_time", sentTools.getJSONObject(0).getJSONObject("function").getString("name"))

        runtime.unload()
    }

    @Test
    fun `streamText passes the assistant's temperature and top_p to the template request`() = runBlocking {
        val native = CapturingNative(nCtxTrain = 4096)
        val runtime = LlamaCppRuntime(native)
        runtime.load("/tmp/m.gguf", emptyList(), 0, { 12_000_000_000L })

        LlamaCppProvider.streamFromLoadedModel(
            runtime = runtime,
            messages = listOf(UIMessage.user("hi Sam")),
            params = TextGenerationParams(
                model = Model(modelId = "test.gguf"),
                temperature = 0.2f,
                topP = 0.5f,
                maxTokens = 64,
            ),
        ).toList()

        val sent = JSONObject(native.capturedRequestJson!!)
        assertEquals(0.2, sent.getDouble("temperature"), 1e-6)
        assertEquals(0.5, sent.getDouble("top_p"), 1e-6)

        runtime.unload()
    }

    @Test
    fun `streamText leaves sampling settings out when the assistant sets none and the model has no defaults`() = runBlocking {
        val native = CapturingNative(nCtxTrain = 4096)
        val runtime = LlamaCppRuntime(native)
        runtime.load("/tmp/m.gguf", emptyList(), 0, { 12_000_000_000L })

        LlamaCppProvider.streamFromLoadedModel(
            runtime = runtime,
            messages = listOf(UIMessage.user("hi Dana")),
            params = TextGenerationParams(model = Model(modelId = "test.gguf"), maxTokens = 64),
        ).toList()

        val sent = JSONObject(native.capturedRequestJson!!)
        assertFalse("an unset temperature must not reach the template", sent.has("temperature"))
        assertFalse("an unset top_p must not reach the template", sent.has("top_p"))
        assertFalse(sent.has("top_k"))
        assertFalse(sent.has("repeat_penalty"))

        runtime.unload()
    }

    // a model's own sampling defaults --------------------------------------------------------

    private suspend fun sentFor(architecture: String, params: TextGenerationParams): JSONObject {
        val native = CapturingNative(nCtxTrain = 4096, architecture = architecture)
        val runtime = LlamaCppRuntime(native)
        runtime.load("/models/renamed-by-the-owner.gguf", emptyList(), 0, { 12_000_000_000L })
        LlamaCppProvider.streamFromLoadedModel(runtime, listOf(UIMessage.user("hi Ayla")), params).toList()
        runtime.unload()
        return JSONObject(native.capturedRequestJson!!)
    }

    @Test
    fun `a Spark-X2_6 model samples as its card says when the assistant sets nothing`() = runBlocking {
        val sent = sentFor("spark2_5", TextGenerationParams(model = Model(modelId = "a.gguf"), maxTokens = 64))
        assertEquals(1.0, sent.getDouble("temperature"), 1e-6)
        assertEquals(0.95, sent.getDouble("top_p"), 1e-6)
        assertEquals("top-k off", 0, sent.getInt("top_k"))
        assertFalse(sent.has("repeat_penalty"))
    }

    @Test
    fun `the assistant's own settings win, and the model fills in the rest`() = runBlocking {
        val sent = sentFor("spark2_5", TextGenerationParams(model = Model(modelId = "a.gguf"), temperature = 0.3f, maxTokens = 64))
        assertEquals(0.3, sent.getDouble("temperature"), 1e-6)
        assertEquals(0.95, sent.getDouble("top_p"), 1e-6)
        assertEquals(0, sent.getInt("top_k"))
    }

    @Test
    fun `Nanbeige and LFM3 models get theirs`() = runBlocking {
        val params = TextGenerationParams(model = Model(modelId = "a.gguf"), maxTokens = 64)
        val nanbeige = sentFor("nanbeige", params)
        assertEquals(0.6, nanbeige.getDouble("temperature"), 1e-6)
        assertEquals(0.95, nanbeige.getDouble("top_p"), 1e-6)
        assertEquals(20, nanbeige.getInt("top_k"))

        val lfm3 = sentFor("lfm3", params)
        assertEquals(0.1, lfm3.getDouble("temperature"), 1e-6)
        assertEquals(50, lfm3.getInt("top_k"))
        assertEquals(1.1, lfm3.getDouble("repeat_penalty"), 1e-6)
        assertFalse("its card names no top-p", lfm3.has("top_p"))
    }

    // thinking settings ------------------------------------------------------------------

    @Test
    fun `the assistant's reasoning level reaches the template request`() = runBlocking {
        val native = CapturingNative(nCtxTrain = 4096)
        val runtime = LlamaCppRuntime(native)
        runtime.load("/tmp/m.gguf", emptyList(), 0, { 12_000_000_000L })

        suspend fun sentAt(level: ReasoningLevel): JSONObject {
            LlamaCppProvider.streamFromLoadedModel(
                runtime = runtime,
                messages = listOf(UIMessage.user("hi Ravi")),
                params = TextGenerationParams(model = Model(modelId = "test.gguf"), maxTokens = 64, reasoningLevel = level),
            ).toList()
            return JSONObject(native.capturedRequestJson!!)
        }

        val high = sentAt(ReasoningLevel.HIGH)
        assertTrue("HIGH thinks", high.getBoolean("enable_thinking"))
        assertEquals("high", high.getJSONObject("chat_template_kwargs").getString("reasoning_effort"))
        // The budget leaves the answer its room: this 64-token reply keeps half of itself for it.
        assertEquals(32, high.getInt("reasoning_budget_tokens"))

        // Before, no thinking setting was sent at all, so the template's default made every
        // thinking model think whatever the assistant said.
        val auto = sentAt(ReasoningLevel.AUTO)
        assertFalse("AUTO does not think on a local model", auto.getBoolean("enable_thinking"))
        assertFalse("no budget without thinking", auto.has("reasoning_budget_tokens"))

        runtime.unload()
    }

    @Test
    fun `a model whose template cannot think is sent no thinking settings once that is known`() = runBlocking {
        val native = CapturingNative(nCtxTrain = 4096, applied = """{"supports_thinking":false}""")
        val runtime = LlamaCppRuntime(native)
        runtime.load("/tmp/m.gguf", emptyList(), 0, { 12_000_000_000L })
        val params = TextGenerationParams(model = Model(modelId = "test.gguf"), maxTokens = 64, reasoningLevel = ReasoningLevel.HIGH)

        // The first request after a load cannot know yet: its applied template tells.
        LlamaCppProvider.streamFromLoadedModel(runtime, listOf(UIMessage.user("hi Ines")), params).toList()
        assertEquals(false, runtime.templateThinks)
        LlamaCppProvider.streamFromLoadedModel(runtime, listOf(UIMessage.user("hi again, Ines")), params).toList()

        val second = JSONObject(native.capturedRequests.last())
        assertFalse(second.has("enable_thinking"))
        assertFalse(second.has("chat_template_kwargs"))
        assertFalse(second.has("reasoning_budget_tokens"))

        runtime.unload()
        assertNull("the next model's template is unknown again", runtime.templateThinks)
    }

    // finish reason --------------------------------------------------------------------------

    private suspend fun lastChunkFor(stop: GenerationStop): StreamChunk {
        val runtime = LlamaCppRuntime(CapturingNative(nCtxTrain = 4096, stop = stop))
        runtime.load("/tmp/m.gguf", emptyList(), 0, { 12_000_000_000L })
        val chunks = LlamaCppProvider.streamFromLoadedModel(
            runtime = runtime,
            messages = listOf(UIMessage.user("hi Tomas")),
            params = TextGenerationParams(model = Model(modelId = "test.gguf"), maxTokens = 64),
        ).toList()
        runtime.unload()
        return chunks.last()
    }

    @Test
    fun `a reply the token cap cut short finishes with length`() = runBlocking {
        // A plain Finish here made a reply cut off inside a tool call look complete, and the
        // generation loop ran the half-written call.
        assertEquals(StreamChunk.Finish(finishReason = "length"), lastChunkFor(GenerationStop.LENGTH))
    }

    @Test
    fun `a reply the model ended itself, or a stop, finishes with no reason`() = runBlocking {
        assertEquals(StreamChunk.Finish(), lastChunkFor(GenerationStop.END))
        assertEquals(StreamChunk.Finish(), lastChunkFor(GenerationStop.STOPPED))
    }

    // chats and helpers ----------------------------------------------------------------------

    @Test
    fun `a chat's generation holds the runtime for its next turn and a helper's releases it`() = runBlocking {
        val runtime = LlamaCppRuntime(CapturingNative(nCtxTrain = 4096))
        runtime.load("/tmp/m.gguf", emptyList(), 0, { 12_000_000_000L })
        val params = TextGenerationParams(model = Model(modelId = "test.gguf"), maxTokens = 64)
        assertFalse("nothing has run yet", runtime.holdsChat())

        LlamaCppProvider.streamFromLoadedModel(runtime, listOf(UIMessage.user("hi Kofi")), params, chat = true).toList()
        assertTrue("the chat's prompt stays warm for its next turn", runtime.holdsChat())

        LlamaCppProvider.generateFromLoadedModel(runtime, listOf(UIMessage.user("a title for Kofi's chat")), params)
        assertFalse("a helper's prompt replaced the chat's", runtime.holdsChat())

        LlamaCppProvider.generateFromLoadedModel(runtime, listOf(UIMessage.user("hi again, Kofi")), params, chat = true)
        assertTrue("a chat turn through generateText holds it as well", runtime.holdsChat())

        runtime.unload()
        assertFalse("an unload drops the chat's prompt", runtime.holdsChat())
    }

    @Test
    fun `a generateText call is a chat turn exactly when it carries a session id`() {
        val model = Model(modelId = "test.gguf")
        assertTrue(LlamaCppProvider.isChatTurn(TextGenerationParams(model = model, sessionId = "conversation-41")))
        assertFalse("helper calls never set one", LlamaCppProvider.isChatTurn(TextGenerationParams(model = model)))
    }

    // load progress --------------------------------------------------------------------------

    @Test
    fun `the native load's progress reaches the caller, on a real load only`() = runBlocking {
        val native = object : LlamaCppNative by NoopNative() {
            override fun loadModel(path: String, onProgress: (Float) -> Unit): Long {
                onProgress(0.25f)
                onProgress(1f)
                return 1L
            }
        }
        val runtime = LlamaCppRuntime(native)
        val loadedPath = AtomicReference<String?>(null)
        val seen = mutableListOf<Float>()

        LlamaCppProvider.ensureLoaded(
            runtime, loadedPath, "/tmp/m.gguf", emptyList(), 0, { 12_000_000_000L },
            onLoadProgress = { seen += it },
        )
        assertEquals(listOf(0.25f, 1f), seen)

        LlamaCppProvider.ensureLoaded(
            runtime, loadedPath, "/tmp/m.gguf", emptyList(), 0, { 12_000_000_000L },
            onLoadProgress = { seen += it },
        )
        assertEquals("an already-loaded model loads nothing, so reports nothing", listOf(0.25f, 1f), seen)

        runtime.unload()
    }

    // resolveModelPath -----------------------------------------------------------------

    @Test
    fun `resolveModelPath throws a named error when the model is not installed`() {
        val error = runCatching {
            LlamaCppProvider.resolveModelPath(emptyMap(), "missing.gguf")
        }.exceptionOrNull()

        assertTrue("expected IllegalStateException, got $error", error is IllegalStateException)
        assertTrue(
            "expected the error to name the model, got '${error?.message}'",
            error?.message?.contains("missing.gguf") == true,
        )
        assertFalse(
            "must not be the generic runtime error a raw applyTemplate call would throw",
            error?.message?.contains("no model is loaded") == true,
        )
    }

    @Test
    fun `resolveModelPath throws when the registered file no longer exists on disk`() {
        val goneePath = "/tmp/definitely-not-here-${System.nanoTime()}.gguf"

        val error = runCatching {
            LlamaCppProvider.resolveModelPath(mapOf("gone.gguf" to goneePath), "gone.gguf")
        }.exceptionOrNull()

        assertTrue("expected IllegalStateException, got $error", error is IllegalStateException)
        assertTrue(error?.message?.contains("gone.gguf") == true)
    }

    @Test
    fun `resolveModelPath returns the installed path when the file exists`() {
        val tmp = File.createTempFile("model", ".gguf")
        tmp.deleteOnExit()

        val resolved = LlamaCppProvider.resolveModelPath(mapOf("model.gguf" to tmp.absolutePath), "model.gguf")

        assertEquals(tmp.absolutePath, resolved)
    }

    // ensureLoaded -----------------------------------------------------------------------

    @Test
    fun `ensureLoaded does not reload the same path twice`() = runBlocking {
        val native = CountingNative()
        val runtime = LlamaCppRuntime(native)
        val loadedPath = AtomicReference<String?>(null)

        LlamaCppProvider.ensureLoaded(runtime, loadedPath, "/tmp/m.gguf", emptyList(), 0, { 12_000_000_000L })
        LlamaCppProvider.ensureLoaded(runtime, loadedPath, "/tmp/m.gguf", emptyList(), 0, { 12_000_000_000L })

        assertEquals(
            "reloading the already-loaded path must not touch native code again",
            1,
            native.loadModelCallCount,
        )

        runtime.unload()
    }

    @Test
    fun `ensureLoaded reloads when the resolved path changes`() = runBlocking {
        val native = CountingNative()
        val runtime = LlamaCppRuntime(native)
        val loadedPath = AtomicReference<String?>(null)

        LlamaCppProvider.ensureLoaded(runtime, loadedPath, "/tmp/a.gguf", emptyList(), 0, { 12_000_000_000L })
        LlamaCppProvider.ensureLoaded(runtime, loadedPath, "/tmp/b.gguf", emptyList(), 0, { 12_000_000_000L })

        assertEquals(2, native.loadModelCallCount)

        runtime.unload()
    }

    /** Like [CountingNative], but measures one specific path as far too big for any memory, so
     *  switching to it makes [LlamaCppRuntime.load] throw a real [ModelTooLargeException] partway
     *  through - after it has already unloaded whatever was loaded before. */
    private class OneModelTooLargeNative(private val tooLargePath: String) : LlamaCppNative by NoopNative() {
        var loadModelCallCount = 0
            private set
        private val small = FakeModel()
        private val huge = FakeModel(weightsBytes = 999_000_000_000L)

        override fun loadModel(path: String, onProgress: (Float) -> Unit): Long {
            loadModelCallCount++
            return 1L
        }
        override fun measureMemory(
            path: String, nCtx: Int, nBatch: Int, nUBatch: Int, cacheTypeK: String, cacheTypeV: String, checkpoints: Boolean,
        ) = (if (path == tooLargePath) huge else small).measure(nCtx, cacheTypeK)
    }

    @Test
    fun `ensureLoaded retries a still-installed model after a failed switch, instead of skipping it`() = runBlocking {
        val native = OneModelTooLargeNative(tooLargePath = "/tmp/big.gguf")
        val runtime = LlamaCppRuntime(native)
        val loadedPath = AtomicReference<String?>(null)

        LlamaCppProvider.ensureLoaded(runtime, loadedPath, "/tmp/small.gguf", emptyList(), 0, { 12_000_000_000L })
        assertEquals(1, native.loadModelCallCount)

        // load() unloads the small model as its first step, then refuses the oversized one.
        val error = runCatching {
            LlamaCppProvider.ensureLoaded(runtime, loadedPath, "/tmp/big.gguf", emptyList(), 0, { 12_000_000_000L })
        }.exceptionOrNull()
        assertTrue("expected ModelTooLargeException, got $error", error is ModelTooLargeException)
        assertEquals("refused before its weights were read", 1, native.loadModelCallCount)

        // The runtime now has nothing loaded, so switching back to the still-installed small
        // model must trigger a real reload rather than being skipped as "already loaded".
        LlamaCppProvider.ensureLoaded(runtime, loadedPath, "/tmp/small.gguf", emptyList(), 0, { 12_000_000_000L })
        assertEquals(
            "the previously-working model must be reloaded after a failed switch, not skipped",
            2,
            native.loadModelCallCount,
        )

        runtime.unload()
    }

    // inputBudgetBytes / replan ----------------------------------------------------------

    @Test
    fun `inputBudgetBytes reserves bytes for the system prompt and the tools that survived`() = runBlocking {
        // n_ctx_train pins the plan to nCtx 4096, so ContextPlanner.inputByteBudget(4096) is
        // a fixed, known figure to check the reservation against.
        val native = CapturingNative(nCtxTrain = 4096)
        val runtime = LlamaCppRuntime(native)
        val tools = listOf(ToolDeclaration("get_weather", jsonBytes = 300))

        runtime.load("/tmp/m.gguf", tools, systemPromptBytes = 500, availableRamBytes = { 12_000_000_000L })

        val expected = ContextPlanner.inputByteBudget(4096) - 500 - 300
        assertEquals(expected, runtime.inputBudgetBytes())

        runtime.unload()
    }

    @Test
    fun `ensureLoaded re-evaluates the per-request plan on a path match instead of returning early`() = runBlocking {
        val native = CapturingNative(nCtxTrain = 4096)
        val runtime = LlamaCppRuntime(native)
        val loadedPath = AtomicReference<String?>(null)
        val manyTools = (1..40).map { ToolDeclaration("tool_$it", jsonBytes = 700) }

        LlamaCppProvider.ensureLoaded(
            runtime, loadedPath, "/tmp/m.gguf", manyTools, systemPromptBytes = 500, availableRamBytes = { 12_000_000_000L },
        )
        val budgetWithManyTools = runtime.inputBudgetBytes()

        // Same path - no reload - but a much smaller tool set for this request. Returning
        // early on the path match would leave the first call's dropped-tools/reserved-bytes
        // plan in effect here too.
        LlamaCppProvider.ensureLoaded(
            runtime, loadedPath, "/tmp/m.gguf", emptyList(), systemPromptBytes = 500, availableRamBytes = { 12_000_000_000L },
        )
        val budgetWithNoTools = runtime.inputBudgetBytes()

        assertEquals("a path match must not reload the model", 1, native.loadModelCallCount)
        assertTrue(
            "the input budget must grow once the tool set shrinks, proving the per-request " +
                "plan was re-evaluated rather than reused from the first call",
            budgetWithNoTools > budgetWithManyTools,
        )

        runtime.unload()
    }

    @Test
    fun `the request's reply cap sizes its prompt budget, on a load and on every later request`() = runBlocking {
        val runtime = LlamaCppRuntime(CapturingNative(nCtxTrain = 4096))
        val loadedPath = AtomicReference<String?>(null)

        LlamaCppProvider.ensureLoaded(runtime, loadedPath, "/tmp/m.gguf", emptyList(), 0, { 12_000_000_000L }, replyTokens = 64)
        assertEquals("a 64-token reply keeps 320 tokens", 4096 - 320 - 750, runtime.inputBudgetTokens())

        LlamaCppProvider.ensureLoaded(runtime, loadedPath, "/tmp/m.gguf", emptyList(), 0, { 12_000_000_000L }, replyTokens = null)
        assertEquals("no cap: the default reply's reserve", ContextPlanner.inputTokenBudget(4096), runtime.inputBudgetTokens())

        runtime.unload()
    }

    // sendDelta / textReset / reasoningReset ----------------------------------------------

    /** Reports a fixed sequence of whole-message parses regardless of what [generate] fed
     *  it, so a test can engineer a specific reset scenario deterministically. [generate]
     *  delivers one "piece" per parse before the last - the last is delivered by the
     *  provider's own final (isPartial = false) parse. The pieces come a full parse interval
     *  apart on [clock], and parses take no time on it, so every piece is parsed. */
    private class ScriptedParseNative(
        private val parses: List<Pair<String, String>>,
        private val clock: AtomicLong,
    ) : LlamaCppNative by NoopNative() {
        private var call = 0
        override fun generate(
            ctxHandle: Long, modelHandle: Long, appliedTemplateJson: String, maxTokens: Int,
            onProgress: (done: Int, total: Int) -> Unit, onStats: (GenerationStats) -> Unit,
            onPiece: (String) -> Boolean,
        ): GenerationStop {
            for (i in 0 until parses.size - 1) {
                if (!onPiece("piece")) return GenerationStop.STOPPED
                clock.addAndGet(LlamaCppProvider.PARSE_INTERVAL_MS)
            }
            return GenerationStop.END
        }
        override fun parseChat(text: String, isPartial: Boolean, parser: String): String {
            val (content, reasoning) = parses[call.coerceAtMost(parses.size - 1)]
            call++
            return """{"role":"assistant","content":"$content","reasoning_content":"$reasoning","tool_calls":[]}"""
        }
    }

    /** Streams [parses] with every piece parsed (see [ScriptedParseNative]) and returns the chunks. */
    private suspend fun streamParses(parses: List<Pair<String, String>>): List<StreamChunk> {
        val clock = AtomicLong(0)
        val runtime = LlamaCppRuntime(ScriptedParseNative(parses, clock))
        runtime.load("/tmp/m.gguf", emptyList(), 0, { 12_000_000_000L })
        val chunks = LlamaCppProvider.streamFromLoadedModel(
            runtime = runtime,
            messages = listOf(UIMessage.user("hi")),
            params = TextGenerationParams(model = Model(modelId = "test.gguf"), maxTokens = 64),
            clockMs = { clock.get() },
        ).toList()
        runtime.unload()
        return chunks
    }

    @Test
    fun `a mid-stream reset does not resend already-streamed text before the next delta catches up`() =
        runBlocking {
            // The second (still-partial) parse reformats what was already sent ("Hello") with a
            // leading space instead of extending it - ChatDeltaTracker flags this as textReset.
            // A later delta still extends past the corrected value, so the reset here is not
            // terminal: naively forwarding the reset delta in full would resend "Hello" a second
            // time on top of what streamed already, producing "Hello Hello!".
            val chunks = streamParses(
                listOf(
                    "Hello" to "",
                    " Hello!" to "",
                    " Hello! Nice to meet you" to "",
                )
            )

            val combined = chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text }

            assertEquals("Hello Nice to meet you", combined)
        }

    @Test
    fun `a reset on the terminal parse forwards the corrected text instead of losing it`() = runBlocking {
        // The third parse - the final, isPartial = false one, with no delta after it - reformats
        // what was already sent ("Hello world") with a leading space instead of extending it.
        // There is no later delta to catch up, so swallowing this reset the way a mid-stream one
        // is swallowed would silently drop the model's real final text. The correction is
        // forwarded in full instead, even though it duplicates the "Hello world" already shown.
        val chunks = streamParses(
            listOf(
                "Hello" to "",
                "Hello world" to "",
                " Hello world!" to "",
            )
        )

        val combined = chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text }

        assertEquals("Hello world Hello world!", combined)
    }

    @Test
    fun `a mid-stream reasoning reset does not resend already-streamed reasoning before the next delta catches up`() =
        runBlocking {
            // The reasoning channel goes through the exact same non-extending reformat as the
            // text case above, followed by a further extension - must not duplicate either.
            val chunks = streamParses(
                listOf(
                    "" to "Thinking",
                    "" to " Thinking!",
                    "answer" to " Thinking! Almost there",
                )
            )

            val combinedReasoning = chunks.filterIsInstance<StreamChunk.ReasoningDelta>()
                .joinToString("") { it.text }

            assertEquals("Thinking Almost there", combinedReasoning)
        }

    @Test
    fun `a reasoning reset on the terminal parse forwards the corrected reasoning instead of losing it`() =
        runBlocking {
            // The reasoning channel's terminal reset must not be silently dropped either -
            // reasoning is user-visible content just like the text channel.
            val chunks = streamParses(
                listOf(
                    "" to "Thinking",
                    "" to "Thinking about it",
                    "answer" to " Thinking about it!",
                )
            )

            val combinedReasoning = chunks.filterIsInstance<StreamChunk.ReasoningDelta>()
                .joinToString("") { it.text }

            assertEquals("Thinking about it Thinking about it!", combinedReasoning)
        }

    // parsing the reply -----------------------------------------------------------------------

    /** Writes [pieces], [msPerPiece] of [clock] apart, and records every parse with what it was
     *  handed and whether it was partial. */
    private class TimedNative(
        private val pieces: List<String>,
        private val clock: AtomicLong,
        private val msPerPiece: Long,
        private val parseMs: Long = 0,
    ) : LlamaCppNative by NoopNative() {
        val parses = Collections.synchronizedList(mutableListOf<Pair<String, Boolean>>())
        val parsersResolved = Collections.synchronizedList(mutableListOf<String>())

        override fun applyTemplate(modelHandle: Long, requestJson: String) = """{"parser":"7","prompt":"a long prompt"}"""
        override fun generate(
            ctxHandle: Long, modelHandle: Long, appliedTemplateJson: String, maxTokens: Int,
            onProgress: (done: Int, total: Int) -> Unit, onStats: (GenerationStats) -> Unit,
            onPiece: (String) -> Boolean,
        ): GenerationStop {
            for (piece in pieces) {
                if (!onPiece(piece)) return GenerationStop.STOPPED
                clock.addAndGet(msPerPiece)
            }
            return GenerationStop.END
        }
        override fun parserOf(appliedTemplateJson: String): String {
            parsersResolved += appliedTemplateJson
            return "parser 7"
        }
        override fun parseChat(text: String, isPartial: Boolean, parser: String): String {
            check(parser == "parser 7") { "parsed with $parser" }
            parses += text to isPartial
            clock.addAndGet(parseMs)
            return """{"role":"assistant","content":"$text","reasoning_content":"","tool_calls":[]}"""
        }
    }

    @Test
    fun `a slow parse pushes the next one back by four times what it took`() = runBlocking {
        val clock = AtomicLong(0)
        // Ten tokens 30 ms apart, and every parse takes 50 ms.
        val pieces = (1..10).map { "w$it " }
        val native = TimedNative(pieces, clock, msPerPiece = 30, parseMs = 50)
        val runtime = LlamaCppRuntime(native)
        runtime.load("/tmp/m.gguf", emptyList(), 0, { 12_000_000_000L })

        LlamaCppProvider.streamFromLoadedModel(
            runtime = runtime,
            messages = listOf(UIMessage.user("Count for Mei")),
            params = TextGenerationParams(model = Model(modelId = "test.gguf"), maxTokens = 64),
            clockMs = { clock.get() },
        ).toList()

        val partial = native.parses.filter { it.second }.map { it.first }
        // The first token comes at 0 ms and its parse ends at 50, so the next is due 200 ms later,
        // at 250: the token at 260 ms is the next one parsed, and the six before it are not.
        assertEquals(listOf(pieces.take(1), pieces.take(8)).map { it.joinToString("") }, partial)
        assertEquals("the end is always parsed, whole", pieces.joinToString("") to false, native.parses.last())
        runtime.unload()
    }

    @Test
    fun `a streaming reply is parsed at most every 100 ms of virtual time, and once more at its end`() = runBlocking {
        val clock = AtomicLong(0)
        // Ten tokens 30 ms apart: at 0, 30, ..., 270 ms.
        val pieces = (1..10).map { "w$it " }
        val native = TimedNative(pieces, clock, msPerPiece = 30)
        val runtime = LlamaCppRuntime(native)
        runtime.load("/tmp/m.gguf", emptyList(), 0, { 12_000_000_000L })

        val chunks = LlamaCppProvider.streamFromLoadedModel(
            runtime = runtime,
            messages = listOf(UIMessage.user("Count for Mei")),
            params = TextGenerationParams(model = Model(modelId = "test.gguf"), maxTokens = 64),
            clockMs = { clock.get() },
        ).toList()

        val partial = native.parses.filter { it.second }.map { it.first }
        // The first token at once, then the tokens at 120 and 240 ms: the others came too soon.
        assertEquals(listOf(pieces.take(1), pieces.take(5), pieces.take(9)).map { it.joinToString("") }, partial)
        assertEquals("the end is always parsed, whole", pieces.joinToString("") to false, native.parses.last())
        assertEquals(4, native.parses.size)
        assertEquals(
            "nothing the throttle skipped is lost",
            pieces.joinToString(""),
            chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text },
        )
        runtime.unload()
    }

    @Test
    fun `the parser is resolved once for a reply, not on each of its parses`() = runBlocking {
        val clock = AtomicLong(0)
        val native = TimedNative((1..6).map { "t$it" }, clock, msPerPiece = LlamaCppProvider.PARSE_INTERVAL_MS)
        val runtime = LlamaCppRuntime(native)
        runtime.load("/tmp/m.gguf", emptyList(), 0, { 12_000_000_000L })

        LlamaCppProvider.streamFromLoadedModel(
            runtime = runtime,
            messages = listOf(UIMessage.user("hi Mei")),
            params = TextGenerationParams(model = Model(modelId = "test.gguf"), maxTokens = 64),
            clockMs = { clock.get() },
        ).toList()

        assertEquals("every piece and the end were parsed", 7, native.parses.size)
        assertEquals(listOf("""{"parser":"7","prompt":"a long prompt"}"""), native.parsersResolved)
        runtime.unload()
    }

    /**
     * A tool call whose last parse needs the model: once the model is freed, a parse fails the
     * way native code refuses one ("the parser of this applied template is gone"). [generate]
     * ends by asking another thread to unload the runtime, the way a request waiting on it would
     * load its own model.
     */
    private class UnloadRaceNative : LlamaCppNative by NoopNative() {
        @Volatile
        var modelFreed = false
        lateinit var runtime: LlamaCppRuntime
        private val unloaded = CountDownLatch(1)

        override fun freeModel(handle: Long) {
            modelFreed = true
        }
        override fun generate(
            ctxHandle: Long, modelHandle: Long, appliedTemplateJson: String, maxTokens: Int,
            onProgress: (done: Int, total: Int) -> Unit, onStats: (GenerationStats) -> Unit,
            onPiece: (String) -> Boolean,
        ): GenerationStop {
            onPiece("<tool_call>{\"name\": \"get_weather\", \"arguments\": {\"city\": \"Oslo\"}}</tool_call>")
            thread(name = "request-waiting-for-the-model") {
                runBlocking { runtime.unload() }
                unloaded.countDown()
            }
            return GenerationStop.END
        }
        override fun parseChat(text: String, isPartial: Boolean, parser: String): String {
            if (!isPartial) {
                // Give the waiting request its chance: before the fix it took the model here.
                unloaded.await(300, TimeUnit.MILLISECONDS)
            }
            check(!modelFreed) { "the parser of this applied template is gone (its model was unloaded)" }
            // The call's arguments only count as complete on the final parse.
            val args = if (isPartial) "{\\\"city\\\": \\\"Os" else "{\\\"city\\\": \\\"Oslo\\\"}"
            return """{"role":"assistant","content":"","reasoning_content":"","tool_calls":[""" +
                """{"id":"call_1","type":"function","function":{"name":"get_weather","arguments":"$args"}}]}"""
        }
    }

    @Test
    fun `the final parse still delivers the tool call when another request unloads the model right after`() = runBlocking {
        val native = UnloadRaceNative()
        val runtime = LlamaCppRuntime(native)
        native.runtime = runtime
        runtime.load("/tmp/m.gguf", emptyList(), 0, { 12_000_000_000L })

        val chunks = LlamaCppProvider.streamFromLoadedModel(
            runtime = runtime,
            messages = listOf(UIMessage.user("Weather in Oslo for Siri?")),
            params = TextGenerationParams(model = Model(modelId = "test.gguf"), maxTokens = 64),
        ).toList()

        val call = chunks.filterIsInstance<StreamChunk.ToolCallStart>().singleOrNull()
        assertEquals("get_weather", call?.toolName)
        assertEquals(
            """{"city": "Oslo"}""",
            chunks.filterIsInstance<StreamChunk.ToolCallDelta>().single().inputDelta,
        )
        assertEquals(StreamChunk.Finish(), chunks.last())
        // The waiting request got the runtime once the reply was done with it.
        repeat(50) { if (!native.modelFreed) Thread.sleep(20) }
        assertTrue(native.modelFreed)
    }
}
