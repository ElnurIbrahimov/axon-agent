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
 * model file it has not loaded. Both numbers come from native code here and must be the ones the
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
        val ctx = LlamaCppJni.nativeCreateContext(model, 512, 512, 512, "f16", "f16", 4)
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
    fun aFileReadWithoutLoadingItReportsWhatTheLoadReports() {
        val files = (listOf(fixture) + otherFixtures).filter { it.exists() }
        assumeTrue("no fixture GGUF present", files.isNotEmpty())
        files.forEach { file ->
            val read = JSONObject(LlamaCppJni.nativeReadModelInfo(file.absolutePath)!!)
            val model = LlamaCppJni.nativeLoadModel(file.absolutePath)
            val loaded = try {
                JSONObject(LlamaCppJni.nativeModelInfo(model))
            } finally {
                LlamaCppJni.nativeFreeModel(model)
            }
            listOf(
                "n_layers", "n_embd", "n_head_kv", "n_embd_head_k", "n_embd_head_v",
                "n_vocab", "n_ctx_train", "sliding_window",
            ).forEach { key ->
                assertEquals("${file.name}: $key", loaded.getLong(key), read.getLong(key))
            }
            // The loader adds up the same tensors; allow for one it leaves out.
            val weights = loaded.getLong("weights_bytes").toDouble()
            assertTrue(
                "${file.name}: weights ${read.getLong("weights_bytes")} against $weights loaded",
                read.getLong("weights_bytes") in (weights * 0.97).toLong()..(weights * 1.03).toLong(),
            )
        }
    }

    @Test
    fun theLibraryNamesTheLlamaCppCommitItWasBuiltFrom() {
        // Speeds learnt on one build are dropped on another; "unknown" is a build made without git.
        val commit = LlamaCppJni.nativeBuildCommit()
        assertTrue("got \"$commit\"", commit == "unknown" || commit.matches(Regex("[0-9a-f]{7,40}")))
    }

    @Test
    fun aFileThatIsNoModelHasNoMetadata() {
        val notAModel = File.createTempFile("not-a-model", ".gguf").apply {
            writeText("plain text, no GGUF header")
            deleteOnExit()
        }
        assertNull(LlamaCppJni.nativeReadModelInfo(notAModel.absolutePath))
        assertNull(LlamaCppJni.nativeReadModelInfo("/data/local/tmp/definitely-missing.gguf"))
    }
}
