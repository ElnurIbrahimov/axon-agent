package me.rerere.llamacpp

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * The provider trims a chat by the applied prompt's real token count and sizes a request from a
 * dry run of a model file's load. Both numbers come from native code here and must be the ones the
 * engine then works with.
 */
@RunWith(AndroidJUnit4::class)
class LlamaCppPromptCountTest {

    private val fixture = File("/data/local/tmp/llamacpp-test.gguf")

    /** The other architectures tools/fetch-test-fixtures.sh pushes, each checked when present. */
    private val otherFixtures = listOf("swa", "recurrent", "conv", "qwen35")
        .map { File("/data/local/tmp/axon-fixtures/$it.gguf") }

    @Before
    fun registerBackends() {
        loadBackendsForTest()
    }

    private fun request(userText: String): String =
        JSONObject()
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", userText)))
            .put("enable_thinking", false)
            .toString()

    @Test
    fun theAppliedPromptsCountIsWhatGenerateReads() {
        assumeTrue("fixture GGUF not present", fixture.exists())
        val model = LlamaCppJni.nativeLoadModel(fixture.absolutePath)
        val ctx = LlamaCppJni.nativeCreateContext(model, 512, 512, 512, "f16", "f16", 4, true)
        try {
            listOf("Say hi", "Zähle bis drei, bitte 😀", "fun main() { println(\"x\".repeat(3)) }").forEach { text ->
                val applied = LlamaCppJni.applyTemplate(model, request(text))
                val counted = JSONObject(applied).getInt("prompt_tokens")
                val stats = mutableListOf<GenerationStats>()

                LlamaCppJni.generate(ctx, model, applied, 1, onStats = { stats += it }) { true }

                // promptTokens is the whole prompt, the part a previous prompt left cached included.
                assertEquals("the count for \"$text\"", stats.single().promptTokens, counted)
                assertTrue("a templated prompt has more than the text's own tokens", counted > 2)
            }
        } finally {
            LlamaCppJni.nativeFreeContext(ctx)
            LlamaCppJni.nativeFreeModel(model)
        }
    }

    @Test
    fun aDryRunMeasuresTheLoadWithoutLoadingIt() {
        val files = (listOf(fixture) + otherFixtures).filter { it.exists() }
        assumeTrue("no fixture GGUF present", files.isNotEmpty())
        files.forEach { file ->
            val small = LlamaCppJni.measureMemory(file.absolutePath, 4096, 512, 512, "f16", "f16")!!
            val large = LlamaCppJni.measureMemory(file.absolutePath, 8192, 512, 512, "f16", "f16")!!
            val model = LlamaCppJni.nativeLoadModel(file.absolutePath)
            val loaded = try {
                JSONObject(LlamaCppJni.nativeModelInfo(model))
            } finally {
                LlamaCppJni.nativeFreeModel(model)
            }
            assertEquals("${file.name}: the context made", 4096, small.nCtx)
            assertEquals("${file.name}: trained context", loaded.getInt("n_ctx_train"), small.nCtxTrain)
            assertEquals("${file.name}: sliding window", loaded.getInt("sliding_window"), small.slidingWindow)
            // The weights as loaded: about the tensors' own size, and more where the output shares
            // the token embedding and the CPU keeps a repacked copy of it for the output (in these
            // small models the embedding is up to two thirds of the weights).
            val weights = loaded.getLong("weights_bytes").toDouble()
            assertTrue(
                "${file.name}: weights ${small.weightsBytes} against $weights loaded",
                small.weightsBytes in (weights * 0.8).toLong()..(weights * 2.0).toLong(),
            )
            assertTrue("${file.name}: the cache grows with the context: $small, $large", large.cacheBytes > small.cacheBytes)
            assertEquals("${file.name}: the weights do not", small.weightsBytes, large.weightsBytes)
            assertTrue("${file.name}: compute buffers are measured", small.computeBytes > 0)
            assertTrue("${file.name}: the architecture is named", small.architecture.isNotEmpty())
        }
        if (fixture.exists()) {
            val dense = LlamaCppJni.measureMemory(fixture.absolutePath, 4096, 512, 512, "f16", "f16")!!
            assertTrue("the dense fixture is dense: $dense", dense.dense)
            val quantised = LlamaCppJni.measureMemory(fixture.absolutePath, 4096, 512, 512, "q8_0", "q8_0")!!
            assertTrue("a q8_0 cache is smaller: $quantised against $dense", quantised.cacheBytes < dense.cacheBytes)
        }
        listOf("recurrent", "conv").map { File("/data/local/tmp/axon-fixtures/$it.gguf") }.filter { it.exists() }.forEach { file ->
            assertTrue("${file.name} has recurrent state", LlamaCppJni.measureMemory(file.absolutePath, 4096, 512, 512, "f16", "f16")!!.recurrent)
        }
    }

    @Test
    fun aWindowCacheHoldsItsWindowNotTheWholeContext() {
        val file = File("/data/local/tmp/axon-fixtures/swa.gguf")
        assumeTrue("sliding-window fixture GGUF not present", file.exists())
        val small = LlamaCppJni.measureMemory(file.absolutePath, 4096, 512, 512, "f16", "f16")!!
        val large = LlamaCppJni.measureMemory(file.absolutePath, 8192, 512, 512, "f16", "f16")!!
        assertTrue("the fixture has a window: $small", small.slidingWindow > 0)
        // A full-size window cache doubles with the context. One kept to its window and a batch
        // is the same at both sizes, so only the full-attention layers double: the dry run uses the
        // setting the context is made with.
        assertTrue("window cache sized to the window: $small, $large", large.cacheBytes < 2 * small.cacheBytes)
    }

    @Test
    fun withCheckpointsOffAWindowCacheHoldsTheWholeContext() {
        val file = File("/data/local/tmp/axon-fixtures/swa.gguf")
        assumeTrue("sliding-window fixture GGUF not present", file.exists())
        // Off, nothing could restore what a cache cut to its window loses: it stays full-size, as
        // before checkpoints, and doubles with the context like a dense one.
        val small = LlamaCppJni.measureMemory(file.absolutePath, 4096, 512, 512, "f16", "f16", checkpoints = false)!!
        val large = LlamaCppJni.measureMemory(file.absolutePath, 8192, 512, 512, "f16", "f16", checkpoints = false)!!
        val cut = LlamaCppJni.measureMemory(file.absolutePath, 8192, 512, 512, "f16", "f16", checkpoints = true)!!
        assertTrue("full-size window cache: $small, $large", large.cacheBytes >= 2 * small.cacheBytes - small.cacheBytes / 16)
        assertTrue("bigger than the one cut to its window: $large, $cut", large.cacheBytes > cut.cacheBytes)
    }

    @Test
    fun theLibraryNamesTheLlamaCppCommitItWasBuiltFrom() {
        // Speeds learnt on one build are dropped on another; "unknown" is a build made without git.
        val commit = LlamaCppJni.nativeBuildCommit()
        assertTrue("got \"$commit\"", commit == "unknown" || commit.matches(Regex("[0-9a-f]{7,40}")))
    }

    @Test
    fun aFileThatIsNoModelHasNoMeasurement() {
        val notAModel = File.createTempFile("not-a-model", ".gguf").apply {
            writeText("plain text, no GGUF header")
            deleteOnExit()
        }
        assertNull(LlamaCppJni.measureMemory(notAModel.absolutePath, 4096, 512, 512, "f16", "f16"))
        assertNull(LlamaCppJni.measureMemory("/data/local/tmp/definitely-missing.gguf", 4096, 512, 512, "f16", "f16"))
    }
}
