package me.rerere.llamacpp

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.File

/** How one catalog file writes its replies, read from its own chat template. */
private class ReplySyntax(
    /** GGUF `general.architecture`, which the model's sampling defaults are keyed by. */
    val architecture: String,
    /** A reply calling get_time_info, as the template writes an assistant's tool call. */
    val toolCall: String,
    /** A reply that thinks and then answers, after the generation prompt with thinking on. */
    val thinking: String,
)

/**
 * Every catalog file, driven through this runtime the way the app drives it: what the picker
 * installs has to load at the planner's smallest context, carry the app's tools into its prompt,
 * have a tool call and its thinking read back by the runtime's own parser, and generate.
 *
 * The files are gigabytes, so nothing fetches them: push them first, and each case skips where its
 * file is absent, as in CI.
 *   adb shell mkdir -p /data/local/tmp/axon-models
 *   adb push LFM3-1.7B-QAD-Q4_0.gguf /data/local/tmp/axon-models/
 */
@RunWith(Parameterized::class)
class LlamaCppCatalogModelsTest(private val name: String, private val entry: LlamaCppCatalogEntry) {

    private val file = File(MODELS_DIR, entry.file)

    @Before
    fun registerBackends() {
        loadBackendsForTest()
    }

    /** Looked up before the file check, so an entry added without its syntax fails even in CI. */
    private fun syntax(): ReplySyntax =
        SYNTAX[entry.file] ?: error("$name: no reply syntax for ${entry.file}; read it from its chat template")

    private fun assumeOnDevice() {
        assumeTrue("$name: push ${entry.file} to $MODELS_DIR to run this", file.exists())
    }

    private fun <T> withModel(block: (model: Long) -> T): T {
        val model = LlamaCppJni.nativeLoadModel(file.absolutePath)
        try {
            return block(model)
        } finally {
            LlamaCppJni.nativeFreeModel(model)
        }
    }

    /** The applied-template blob for one user message, kept as the exact text native code returned. */
    private fun blob(model: Long, userText: String, withTool: Boolean, thinking: Boolean, temperature: Double? = null): String =
        LlamaCppJni.applyTemplate(
            model,
            JSONObject()
                .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", userText)))
                .put("enable_thinking", thinking)
                .apply {
                    if (withTool) put("tools", JSONArray(TIME_TOOL))
                    if (temperature != null) put("temperature", temperature)
                }
                .toString(),
        )

    @Test
    fun aDryRunMeasuresItAndItLoadsAtTheSmallestContext() {
        val syntax = syntax()
        assumeOnDevice()
        // What the planner asks first: what a load at its smallest context would hold, read
        // without allocating anything.
        val measure = checkNotNull(LlamaCppJni.measureMemory(file.absolutePath, CONTEXT, BATCH, BATCH, "f16", "f16")) {
            "$name: the dry run could not read the file"
        }
        assertEquals("$name: architecture", syntax.architecture, measure.architecture)
        assertNotNull(
            "$name: no sampling defaults for ${measure.architecture}",
            SamplerDefaults.forArchitecture(measure.architecture),
        )
        assertTrue("$name: weights ${measure.weightsBytes}", measure.weightsBytes > 0)
        assertTrue("$name: cache ${measure.cacheBytes}", measure.cacheBytes > 0)
        assertTrue("$name: trained context ${measure.nCtxTrain}", measure.nCtxTrain >= CONTEXT)

        withModel { model ->
            val ctx = LlamaCppJni.nativeCreateContext(model, CONTEXT, BATCH, BATCH, "f16", "f16", THREADS, true)
            try {
                assertTrue("$name: no context at $CONTEXT tokens", ctx != 0L)
            } finally {
                LlamaCppJni.nativeFreeContext(ctx)
            }
        }
    }

    @Test
    fun theTemplateCarriesTheToolAndAgreesWithTheCatalogTags() {
        syntax()
        assumeOnDevice()
        // The install decides a model's REASONING mark from this, read from the file alone.
        assertEquals(
            "$name: the thinking tag must match the template",
            "thinking" in entry.tags,
            LlamaCppJni.templateSupportsThinking(file.absolutePath),
        )
        withModel { model ->
            val applied = JSONObject(blob(model, "What time is it?", withTool = true, thinking = false))
            assertTrue("$name: the tool must reach the prompt", applied.getString("prompt").contains("get_time_info"))
            assertEquals("$name: supports_thinking", "thinking" in entry.tags, applied.getBoolean("supports_thinking"))
            assertTrue("$name: the catalog says it calls tools", "tools" in entry.tags)
            assertTrue("$name: a declared tool must constrain the reply with a grammar", applied.getString("grammar").isNotBlank())
            assertTrue("$name: the reply's parser must be kept", applied.getString("parser").isNotBlank())
        }
    }

    @Test
    fun aToolCallInTheTemplatesOwnSyntaxParsesBack() {
        val syntax = syntax()
        assumeOnDevice()
        withModel { model ->
            // Thinking off, as the app asks unless the assistant chose a level that thinks.
            val blob = blob(model, "What time is it?", withTool = true, thinking = false)
            // The parse the provider runs on every reply: by the kept parser's id, over the reply
            // tokenized with this model's vocabulary.
            val parsed = LlamaCppRuntime().replyParser(blob).parse(syntax.toolCall, false)
            val calls = JSONObject(parsed).optJSONArray("tool_calls")
            assertTrue("$name: one tool call expected, parsed $parsed", calls != null && calls.length() == 1)
            // And what the provider does with that parse next: a call whose arguments came back
            // blank would be dropped here, which a tool without parameters risks.
            val delta = ChatDeltaTracker().consume(parsed, isPartial = false)
            assertEquals("$name: parsed $parsed", listOf("get_time_info"), delta.completedToolCalls.map { it.name })
            assertTrue("$name: no text besides the call, parsed $parsed", delta.textDelta.isBlank())
        }
    }

    @Test
    fun thinkingInTheTemplatesOwnSyntaxIsReadAsReasoning() {
        val syntax = syntax()
        assumeOnDevice()
        withModel { model ->
            // With the tool declared, as in every agent chat, so the split is the tool-call
            // parser's, not only the plain one's.
            val blob = blob(model, "Is 7 prime?", withTool = true, thinking = true)
            val parsed = JSONObject(LlamaCppRuntime().replyParser(blob).parse(syntax.thinking, false))
            val reasoning = parsed.optString("reasoning_content")
            val content = parsed.optString("content")
            assertTrue("$name: the thinking must be reasoning, parsed $parsed", reasoning.contains(REASONING))
            assertTrue("$name: the answer must be content, parsed $parsed", content.contains(ANSWER))
            assertTrue("$name: the thinking must not stay in content, parsed $parsed", !content.contains(REASONING))
            assertTrue("$name: no tool call, parsed $parsed", parsed.optJSONArray("tool_calls") == null)
        }
    }

    @Test
    fun aGreedyGenerationOfSixteenTokensWritesText() {
        syntax()
        assumeOnDevice()
        withModel { model ->
            val ctx = LlamaCppJni.nativeCreateContext(model, CONTEXT, BATCH, BATCH, "f16", "f16", THREADS, true)
            try {
                val blob = blob(model, "Say hello in one short sentence.", withTool = false, thinking = false, temperature = 0.0)
                val text = StringBuilder()
                val stop = LlamaCppJni.generate(ctx, model, blob, 16) { piece ->
                    text.append(piece)
                    true
                }
                assertTrue("$name: expected text, got '$text' ($stop)", text.isNotBlank())
            } finally {
                LlamaCppJni.nativeFreeContext(ctx)
            }
        }
    }

    companion object {
        private const val MODELS_DIR = "/data/local/tmp/axon-models"

        /** The planner's smallest context: the least any catalog model is ever loaded with. */
        private val CONTEXT = ContextPlanner.LADDER.first()

        /** The batch the planner plans with. */
        private const val BATCH = 512
        private const val THREADS = 4

        private const val REASONING = "7 has no divisors but 1 and itself."
        private const val ANSWER = "Yes, 7 is prime."

        /** A tool without parameters, in the shape ChatRequestMapper sends one. */
        private const val TIME_TOOL =
            """[{"type":"function","function":{"name":"get_time_info","description":"Get the current date, time and time zone","parameters":{"type":"object","properties":{}}}}]"""

        /**
         * Each file's replies as its chat template writes an assistant turn, after the generation
         * prompt: the tool call with thinking off (the generation prompt already closed the
         * thinking), and thinking then an answer with thinking on (the generation prompt opened it).
         */
        private val SYNTAX = mapOf(
            // render_tool_calls writes "<tool_call>\n<function=NAME>\n", one
            // "<parameter=K>\nV\n</parameter>\n" per argument, then "</function>\n</tool_call>".
            // The generation prompt ends in "<think>", which a bare "</think>" closes.
            "LFM3-1.7B-QAD-Q4_0.gguf" to ReplySyntax(
                architecture = "lfm3",
                toolCall = "<tool_call>\n<function=get_time_info>\n</function>\n</tool_call>",
                thinking = "$REASONING</think>$ANSWER",
            ),
            // '<tool_call>' + the name, '<arg_key>K</arg_key><arg_value>V</arg_value>' per argument,
            // then '</tool_call>', with no newlines. The generation prompt ends in "<think>".
            "Spark-X2.6-4B-Q4_0.gguf" to ReplySyntax(
                architecture = "spark2_5",
                toolCall = "<tool_call>get_time_info</tool_call>",
                thinking = "$REASONING</think>$ANSWER",
            ),
            // The default 'xml' tool_call_format: '<tool_call>\n<function=' + name + '>\n', one
            // '<parameter=K>\nV\n</parameter>\n' per argument, then '</function>\n</tool_call>'.
            // The generation prompt ends in "<think>\n", and "\n</think>\n\n" comes before the answer.
            "Nanbeige4.3-3B-Q4_K_M.gguf" to ReplySyntax(
                architecture = "nanbeige",
                toolCall = "<tool_call>\n<function=get_time_info>\n</function>\n</tool_call>",
                thinking = "$REASONING\n</think>\n\n$ANSWER",
            ),
        )

        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun entries(): List<Array<Any>> = LlamaCppCatalog.ENTRIES.map { arrayOf<Any>(it.displayName, it) }
    }
}
