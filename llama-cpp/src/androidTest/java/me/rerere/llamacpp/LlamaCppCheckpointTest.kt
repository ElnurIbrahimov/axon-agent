package me.rerere.llamacpp

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Prompts on caches that cannot be cut back at any position start from checkpoints
 * ([PromptCheckpoints]): a sliding window (Gemma 3), a recurrent state next to attention
 * (Granite 4.0 H) and short convolutions next to attention (LFM2.5). Whatever the cache starts
 * from, greedy decoding must give what a fresh context gives. Each fixture that
 * tools/fetch-test-fixtures.sh pushed is checked; the dense one is covered in LlamaCppGenerateTest.
 *
 * The comparison is exact, so both runs must compute every token alike. A small model's first
 * answer token can sit within a fraction of a logit of the next, and the CPU kernels round a token
 * differently in a batch of another size: Granite's first token here moves by about 0.6 between
 * prompts sliced at 176 and at 179, enough to change the answer. A run whose warm turn read a
 * different prompt than the cold one checkpoints at other points, so it reads one token per ubatch,
 * which computes each token the same way however the prompt is sliced.
 */
@RunWith(AndroidJUnit4::class)
class LlamaCppCheckpointTest {

    private val fixtures = listOf("swa", "recurrent", "conv")
        .map { it to File("/data/local/tmp/axon-fixtures/$it.gguf") }

    @Before
    fun registerBackends() {
        loadBackendsForTest()
    }

    private fun present(): List<Pair<String, File>> =
        fixtures.filter { it.second.exists() }.also { assumeTrue("no checkpointed fixture GGUF present", it.isNotEmpty()) }

    private fun <T> withModel(file: File, block: (Long) -> T): T {
        val model = LlamaCppJni.nativeLoadModel(file.absolutePath)
        try {
            return block(model)
        } finally {
            LlamaCppJni.nativeFreeModel(model)
        }
    }

    private fun <T> withContext(model: Long, nCtx: Int, batch: Int, ubatch: Int = batch, block: (Long) -> T): T {
        // One thread: with one token per ubatch, four threads on CI's two-core emulator spin on each
        // other at every token and read at 0.4 tokens/s, past the job's two hours.
        val ctx = LlamaCppJni.nativeCreateContext(model, nCtx, batch, ubatch, "f16", "f16", 1, true)
        try {
            return block(ctx)
        } finally {
            LlamaCppJni.nativeFreeContext(ctx)
        }
    }

    private fun facts(count: Int) = (1..count).joinToString(" ") { "Fact $it: the number $it is a number." }

    private val count = "Count from 1 to 20, separated by commas."

    /** A greedy request for [messages] (role to text), thinking off. */
    private fun applied(model: Long, vararg messages: Pair<String, String>): String =
        LlamaCppJni.applyTemplate(
            model,
            JSONObject()
                .put("messages", JSONArray().apply { messages.forEach { (role, text) -> put(JSONObject().put("role", role).put("content", text)) } })
                .put("enable_thinking", false)
                .put("temperature", 0.0)
                .toString(),
        )

    /** [blob] with a reply that never ends on its own: only the token cap stops it. */
    private fun endless(blob: String): String = JSONObject(blob)
        .put("grammar", "root ::= \"x\" root")
        .put("grammar_lazy", false)
        .put("grammar_triggers", JSONArray())
        // A non-lazy tool-call grammar is otherwise advanced past the generation prompt already in
        // the prompt, and this one does not accept those tokens.
        .put("generation_prompt", "")
        .toString()

    private class Run(val text: String, val stats: GenerationStats, val stop: GenerationStop)

    private fun run(
        ctx: Long,
        model: Long,
        blob: String,
        maxTokens: Int,
        stopAfterPieces: Int = Int.MAX_VALUE,
        onProgress: (Int, Int) -> Unit = { _, _ -> },
    ): Run {
        val text = StringBuilder()
        var pieces = 0
        var stats: GenerationStats? = null
        val stop = LlamaCppJni.generate(ctx, model, blob, maxTokens, onProgress = onProgress, onStats = { stats = it }) { piece ->
            text.append(piece)
            ++pieces < stopAfterPieces
        }
        return Run(text.toString(), stats!!, stop)
    }

    private fun promptTokens(blob: String) = JSONObject(blob).getInt("prompt_tokens")

    /**
     * A prompt and a reply after it that leave the cache unable to serve the same prompt again as
     * it is. A recurrent state is then past the prompt's end, whatever the reply. A sliding window's
     * cache holds the window and one batch (64 here), rounded up to 256 cells: the prompt is longer
     * than the window and the reply long enough to push the prompt's last window out of the cache.
     */
    private class Regeneration(val blob: String, val nCtx: Int, val reply: Int)

    private fun regeneration(model: Long): Regeneration {
        val window = JSONObject(LlamaCppJni.nativeModelInfo(model)).getInt("sliding_window")
        val minTokens = if (window > 0) window + 100 else 150
        var factCount = 10
        var blob = applied(model, "user" to "${facts(factCount)}\n$count")
        while (promptTokens(blob) < minTokens) {
            factCount += 10
            blob = applied(model, "user" to "${facts(factCount)}\n$count")
        }
        val reply = if (window > 0) 330 else 8
        val nCtx = (promptTokens(blob) + reply + 64 + 255) / 256 * 256
        return Regeneration(blob, nCtx, reply)
    }

    @Test
    fun aRegeneratedReplyStartsFromACheckpointAndMatchesAColdRun() {
        present().forEach { (name, file) ->
            withModel(file) { model ->
                val scenario = regeneration(model)
                val warm = withContext(model, scenario.nCtx, 64) { ctx ->
                    assertEquals("$name: the endless reply ends at its cap", GenerationStop.LENGTH, run(ctx, model, endless(scenario.blob), scenario.reply).stop)
                    run(ctx, model, scenario.blob, 8)
                }
                val cold = withContext(model, scenario.nCtx, 64) { ctx -> run(ctx, model, scenario.blob, 8) }
                val total = promptTokens(scenario.blob)
                // The cache as it is would keep all but the last token; a checkpoint keeps less.
                assertTrue(
                    "$name: reused ${warm.stats.reusedTokens} of $total, from a checkpoint",
                    warm.stats.reusedTokens in 1 until total - 1,
                )
                assertEquals("$name: warm and cold give the same greedy tokens", cold.text, warm.text)
                assertTrue("$name: a reply came", cold.text.isNotEmpty())
            }
        }
    }

    @Test
    fun aCheckpointThatDoesNotLoadFallsBackToReadingTheWholePrompt() {
        present().forEach { (name, file) ->
            withModel(file) { model ->
                val scenario = regeneration(model)
                val warm = withContext(model, scenario.nCtx, 64) { ctx ->
                    run(ctx, model, endless(scenario.blob), scenario.reply)
                    assertTrue("$name: the prompt was checkpointed", LlamaCppJni.nativeDamageCheckpoints(ctx) > 0)
                    run(ctx, model, scenario.blob, 8)
                }
                val cold = withContext(model, scenario.nCtx, 64) { ctx -> run(ctx, model, scenario.blob, 8) }
                assertEquals("$name: nothing is reused once the checkpoint fails", 0, warm.stats.reusedTokens)
                assertEquals("$name: the whole prompt was read", promptTokens(scenario.blob), warm.stats.promptTokens)
                assertEquals("$name: warm and cold give the same greedy tokens", cold.text, warm.text)
            }
        }
    }

    @Test
    fun aStopWhileReadingThePromptThenTheSamePromptMatchesAColdRun() {
        present().forEach { (name, file) ->
            withModel(file) { model ->
                // Batch 8, so the prompt is read in many slices; the Stop lands between two of them.
                val blob = applied(model, "user" to "${facts(12)}\n$count")
                val warm = withContext(model, 512, 8) { ctx ->
                    var slices = 0
                    val stopped = run(ctx, model, blob, 8, onProgress = { _, _ -> if (++slices == 3) LlamaCppJni.nativeCancelGeneration(ctx) })
                    assertEquals("$name: stopped", GenerationStop.STOPPED, stopped.stop)
                    assertEquals("$name: stopped while reading", 0, stopped.stats.decodedTokens)
                    LlamaCppJni.nativeResetCancel(ctx)
                    run(ctx, model, blob, 8)
                }
                val cold = withContext(model, 512, 8) { ctx -> run(ctx, model, blob, 8) }
                assertEquals("$name: the three slices read before the Stop are reused", 24, warm.stats.reusedTokens)
                assertEquals("$name: warm and cold give the same greedy tokens", cold.text, warm.text)
            }
        }
    }

    @Test
    fun aFollowUpAfterAStoppedReplyReusesTheCacheAndMatchesAColdRun() {
        present().forEach { (name, file) ->
            withModel(file) { model ->
                val question = "${facts(15)}\nWhat is fact 3?"
                val first = applied(model, "user" to question)
                val (warm, followUp) = withContext(model, 1024, 8, ubatch = 1) { ctx ->
                    // Stopped a few pieces in, as the Stop button does; a reply that ends sooner
                    // leaves the same kind of cache.
                    val partial = run(ctx, model, first, 64, stopAfterPieces = 3)
                    assertTrue("$name: stopped, got ${partial.stop}", partial.stop != GenerationStop.LENGTH)
                    val next = applied(model, "user" to question, "assistant" to partial.text, "user" to count)
                    run(ctx, model, next, 8) to next
                }
                val cold = withContext(model, 1024, 8, ubatch = 1) { ctx -> run(ctx, model, followUp, 8) }
                assertTrue("$name: the follow-up reuses the cache: ${warm.stats}", warm.stats.reusedTokens > 0)
                assertEquals("$name: warm and cold give the same greedy tokens", cold.text, warm.text)
            }
        }
    }

    @Test
    fun aTrimmedHistoryGoesOnFromTheEndOfTheSystemPromptAndMatchesAColdRun() {
        present().forEach { (name, file) ->
            withModel(file) { model ->
                // Older turns cut from the front, as the provider trims a long chat: the new prompt
                // shares the system prompt and the first user message's opening, then differs.
                val system = "system" to "${facts(8)}\nAnswer briefly."
                val full = applied(model, system, "user" to "Remember the colour blue.", "assistant" to "I will remember blue.", "user" to count)
                val trimmed = applied(model, system, "user" to count)
                val warm = withContext(model, 1024, 8, ubatch = 1) { ctx ->
                    run(ctx, model, full, 8)
                    run(ctx, model, trimmed, 8)
                }
                val cold = withContext(model, 1024, 8, ubatch = 1) { ctx -> run(ctx, model, trimmed, 8) }
                // Without message delimiters the first user message's start is unknown, and a
                // recurrent state then has nothing before it to start from.
                if (JSONObject(full).getJSONArray("message_delimiters").length() > 0) {
                    assertTrue("$name: the system prompt is reused: ${warm.stats}", warm.stats.reusedTokens > 0)
                }
                assertEquals("$name: warm and cold give the same greedy tokens", cold.text, warm.text)
            }
        }
    }

    @Test
    fun anEditOfTheLastMessageReusesWhatComesBeforeItAndMatchesAColdRun() {
        present().forEach { (name, file) ->
            withModel(file) { model ->
                val history = arrayOf("user" to "${facts(15)}\nRemember these.", "assistant" to "I will remember them.")
                val asked = applied(model, *history, "user" to "What is fact 3? Then count from 1 to 5.")
                val edited = applied(model, *history, "user" to count)
                val warm = withContext(model, 1024, 8, ubatch = 1) { ctx ->
                    run(ctx, model, asked, 16)
                    run(ctx, model, edited, 8)
                }
                val cold = withContext(model, 1024, 8, ubatch = 1) { ctx -> run(ctx, model, edited, 8) }
                // Without message delimiters the last user message's start is unknown, and the
                // near-end checkpoints land inside the edited message here (n - 5 with single-token
                // batches; n - 512 in the app, before any message shorter than that).
                if (JSONObject(asked).getJSONArray("message_delimiters").length() > 0) {
                    assertTrue("$name: the history before the edited message is reused: ${warm.stats}", warm.stats.reusedTokens > 0)
                }
                assertEquals("$name: warm and cold give the same greedy tokens", cold.text, warm.text)
            }
        }
    }
}
