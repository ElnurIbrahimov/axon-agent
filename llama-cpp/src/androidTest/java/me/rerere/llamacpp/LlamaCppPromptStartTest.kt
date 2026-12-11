package me.rerere.llamacpp

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.RandomAccessFile

/**
 * Saved prompt starts ([PromptStarts]) on each fixture tools/fetch-test-fixtures.sh pushed: a chat
 * saves the start its prompt shares with every chat of the assistant (the system prompt and the
 * tools), and a second, different chat loads it instead of reading it. Whatever the cache starts
 * from, greedy decoding must give what a fresh context gives, so every context reads one token per
 * ubatch with one thread, as in [LlamaCppCheckpointTest].
 */
@RunWith(AndroidJUnit4::class)
class LlamaCppPromptStartTest {

    private val fixtures = listOf("dense", "swa", "recurrent", "conv")
        .map { it to File("/data/local/tmp/axon-fixtures/$it.gguf") }

    private val dir = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "prompt-start-test")

    @Before
    fun setUp() {
        loadBackendsForTest()
        dir.deleteRecursively()
        dir.mkdirs()
    }

    @After
    fun cleanUp() {
        dir.deleteRecursively()
    }

    private fun present(): List<Pair<String, File>> =
        fixtures.filter { it.second.exists() }.also { assumeTrue("no fixture GGUF present", it.isNotEmpty()) }

    private fun <T> withModel(file: File, block: (Long) -> T): T {
        val model = LlamaCppJni.nativeLoadModel(file.absolutePath)
        try {
            return block(model)
        } finally {
            LlamaCppJni.nativeFreeModel(model)
        }
    }

    private fun <T> withContext(model: Long, nCtx: Int = 1024, block: (Long) -> T): T {
        // One thread, one token per ubatch: four threads on CI's two-core emulator spin on each
        // other at every token.
        val ctx = LlamaCppJni.nativeCreateContext(model, nCtx, 8, 1, "f16", "f16", 1, true)
        try {
            return block(ctx)
        } finally {
            LlamaCppJni.nativeFreeContext(ctx)
        }
    }

    private fun facts(count: Int) = (1..count).joinToString(" ") { "Fact $it: the number $it is a number." }

    private val systemPrompt = "You are Orla, a careful assistant.\n${facts(6)}\nAnswer briefly."

    private val tools = JSONArray().put(
        JSONObject().put("type", "function").put(
            "function",
            JSONObject()
                .put("name", "get_time")
                .put("description", "The time now.")
                .put("parameters", JSONObject().put("type", "object").put("properties", JSONObject())),
        ),
    )

    /** A chat's greedy request with [system] and the tools, then [user]; thinking off. */
    private fun applied(model: Long, system: String, user: String): String =
        LlamaCppJni.applyTemplate(
            model,
            JSONObject()
                .put(
                    "messages",
                    JSONArray()
                        .put(JSONObject().put("role", "system").put("content", system))
                        .put(JSONObject().put("role", "user").put("content", user)),
                )
                .put("tools", tools)
                .put("enable_thinking", false)
                .put("temperature", 0.0)
                .put("shared_start", true)
                .toString(),
        )

    private fun start(blob: String) = PromptStarts.startOf(blob)!!

    private class Run(val text: String, val stats: GenerationStats, val outcomes: List<PromptStartOutcome>, val stop: GenerationStop)

    private fun run(
        ctx: Long,
        model: Long,
        blob: String,
        request: PromptStartRequest? = null,
        allowed: () -> Boolean = { true },
    ): Run {
        val text = StringBuilder()
        var stats: GenerationStats? = null
        val outcomes = mutableListOf<PromptStartOutcome>()
        val stop = LlamaCppJni.generate(
            ctx, model, blob, 8,
            onStats = { stats = it },
            start = request,
            startAllowed = allowed,
            onStart = { outcome, _ -> outcomes += outcome },
        ) { piece ->
            text.append(piece)
            true
        }
        return Run(text.toString(), stats!!, outcomes, stop)
    }

    private fun save(file: File) = PromptStartRequest(file.path, load = false, saveMaxBytes = Long.MAX_VALUE / 4)

    private fun load(file: File) = PromptStartRequest(file.path, load = true, saveMaxBytes = Long.MAX_VALUE / 4)

    @Test
    fun aSecondChatWithTheSameStartLoadsItAndMatchesAColdRun() {
        present().forEach { (name, fixture) ->
            withModel(fixture) { model ->
                val first = applied(model, systemPrompt, "What is fact 2?")
                val second = applied(model, systemPrompt, "Count from 1 to 20, separated by commas.")
                val shared = start(first)
                assertEquals("$name: both chats share one start", shared, start(second))
                val file = File(dir, "$name.state")

                val saved = withContext(model) { ctx -> run(ctx, model, first, save(file)) }
                assertEquals("$name: the first chat saves its start", listOf(PromptStartOutcome.SAVED), saved.outcomes)
                assertTrue("$name: saved", file.isFile && file.length() > 0)

                val warm = withContext(model) { ctx -> run(ctx, model, second, load(file)) }
                val cold = withContext(model) { ctx -> run(ctx, model, second) }
                assertEquals("$name: the second chat loads it", listOf(PromptStartOutcome.LOADED), warm.outcomes)
                assertTrue(
                    "$name: reused ${warm.stats.reusedTokens}, the start is ${shared.tokens}",
                    warm.stats.reusedTokens >= shared.tokens,
                )
                assertEquals("$name: a cold run reuses nothing", 0, cold.stats.reusedTokens)
                assertEquals("$name: warm and cold give the same greedy tokens", cold.text, warm.text)
                assertTrue("$name: a reply came", cold.text.isNotEmpty())
            }
        }
    }

    @Test
    fun aDamagedOrCutStartFallsBackToReadingTheWholePrompt() {
        present().forEach { (name, fixture) ->
            withModel(fixture) { model ->
                val first = applied(model, systemPrompt, "What is fact 2?")
                val second = applied(model, systemPrompt, "Count from 1 to 20, separated by commas.")
                val file = File(dir, "$name.state")
                withContext(model) { ctx -> run(ctx, model, first, save(file)) }

                // Bytes in the middle of the saved state turned over: the checksum no longer matches.
                RandomAccessFile(file, "rw").use { raf ->
                    raf.seek(raf.length() / 2)
                    val bytes = ByteArray(16)
                    raf.readFully(bytes)
                    raf.seek(raf.length() / 2)
                    raf.write(bytes.map { (it.toInt() xor 0xFF).toByte() }.toByteArray())
                }
                val damaged = withContext(model) { ctx -> run(ctx, model, second, load(file)) }
                assertEquals(
                    "$name: dropped, then saved anew as the prompt was read",
                    listOf(PromptStartOutcome.DROPPED, PromptStartOutcome.SAVED),
                    damaged.outcomes,
                )
                assertEquals("$name: nothing is reused from a damaged start", 0, damaged.stats.reusedTokens)

                // Cut short, as a full disk or a killed write would leave it.
                RandomAccessFile(file, "rw").use { raf -> raf.setLength(raf.length() / 2) }
                val cut = withContext(model) { ctx -> run(ctx, model, second, load(file)) }
                assertEquals("$name: a cut start is dropped too", PromptStartOutcome.DROPPED, cut.outcomes.first())
                assertEquals("$name: nothing is reused from a cut start", 0, cut.stats.reusedTokens)

                val cold = withContext(model) { ctx -> run(ctx, model, second) }
                assertEquals("$name: the whole prompt was read", cold.stats.promptTokens, damaged.stats.promptTokens)
                assertEquals("$name: the damaged run gives the cold tokens", cold.text, damaged.text)
                assertEquals("$name: the cut run gives the cold tokens", cold.text, cut.text)
            }
        }
    }

    @Test
    fun aDifferentSystemPromptGetsADifferentFile() {
        present().forEach { (name, fixture) ->
            withModel(fixture) { model ->
                val one = applied(model, systemPrompt, "What is fact 2?")
                val other = applied(model, "You are Tomas, a terse assistant.\n${facts(6)}\nAnswer in one line.", "What is fact 2?")
                assertNotEquals("$name: another system prompt starts otherwise", start(one).hash, start(other).hash)

                val starts = PromptStarts(dir, usableBytes = { Long.MAX_VALUE / 2 })
                withContext(model) { ctx ->
                    val owner = PromptStarts.Owner(
                        fixture.path, fixture.length(), fixture.lastModified(),
                        LlamaCppJni.nativeBuildCommit(), LlamaCppJni.nativeStateSettings(ctx),
                    )
                    val oneRequest = starts.requestFor(PromptStarts.key(owner, start(one)))!!
                    val otherRequest = starts.requestFor(PromptStarts.key(owner, start(other)))!!
                    assertNotEquals("$name: two files", oneRequest.path, otherRequest.path)
                    assertEquals(listOf(PromptStartOutcome.SAVED), run(ctx, model, one, oneRequest).outcomes)
                    assertEquals(listOf(PromptStartOutcome.SAVED), run(ctx, model, other, otherRequest).outcomes)
                    assertTrue("$name: both are kept", File(oneRequest.path).isFile && File(otherRequest.path).isFile)
                    assertFalse(
                        "$name: the other's file is not offered for the first",
                        starts.requestFor(PromptStarts.key(owner, start(one)))!!.path == otherRequest.path,
                    )
                }
                starts.clear()
            }
        }
    }

    @Test
    fun aChatTheCacheOrACheckpointServesDoesNotLoadTheStart() {
        present().forEach { (name, fixture) ->
            withModel(fixture) { model ->
                val first = applied(model, systemPrompt, "What is fact 2?")
                val second = applied(model, systemPrompt, "Count from 1 to 20, separated by commas.")
                val shared = start(first)
                val file = File(dir, "$name.state")
                // The next chat on the same context: the cache serves the start as it is, or a
                // checkpoint does, the one where the start ends (or at most the first user message's
                // delimiter short of it), a window's and a recurrent state's too, and a template
                // without delimiters gets that checkpoint as well. Memory beats storage there.
                val warm = withContext(model) { ctx ->
                    assertEquals(listOf(PromptStartOutcome.SAVED), run(ctx, model, first, save(file)).outcomes)
                    run(ctx, model, second, load(file))
                }
                val cold = withContext(model) { ctx -> run(ctx, model, second) }
                assertTrue("$name: nothing loaded from storage: ${warm.outcomes}", warm.outcomes.isEmpty())
                assertTrue(
                    "$name: reused ${warm.stats.reusedTokens}, the start is ${shared.tokens}",
                    warm.stats.reusedTokens > shared.tokens - 64,
                )
                assertEquals("$name: warm and cold give the same greedy tokens", cold.text, warm.text)
            }
        }
    }

    @Test
    fun aStartSavedAtOneContextSizeLoadsIntoALargerOne() {
        present().forEach { (name, fixture) ->
            withModel(fixture) { model ->
                val first = applied(model, systemPrompt, "What is fact 2?")
                val second = applied(model, systemPrompt, "Count from 1 to 20, separated by commas.")
                val file = File(dir, "$name.state")
                val small = withContext(model, nCtx = 1024) { ctx ->
                    assertEquals(listOf(PromptStartOutcome.SAVED), run(ctx, model, first, save(file)).outcomes)
                    LlamaCppJni.nativeStateSettings(ctx)
                }
                val (large, warm) = withContext(model, nCtx = 2048) { ctx ->
                    LlamaCppJni.nativeStateSettings(ctx) to run(ctx, model, second, load(file))
                }
                val cold = withContext(model, nCtx = 2048) { ctx -> run(ctx, model, second) }
                assertEquals("$name: one key for both sizes", small, large)
                assertEquals("$name: loaded into the larger context", listOf(PromptStartOutcome.LOADED), warm.outcomes)
                assertTrue("$name: the start was reused", warm.stats.reusedTokens >= start(second).tokens)
                assertEquals("$name: warm and cold give the same greedy tokens", cold.text, warm.text)
            }
        }
    }

    @Test
    fun aStopOrTheSwitchTurnedOffLeavesTheStartAlone() {
        present().take(1).forEach { (name, fixture) ->
            withModel(fixture) { model ->
                val first = applied(model, systemPrompt, "What is fact 2?")
                val second = applied(model, systemPrompt, "Count from 1 to 20, separated by commas.")
                val file = File(dir, "$name.state")
                withContext(model) { ctx ->
                    // Turned off while the prompt was read: nothing is written.
                    val off = run(ctx, model, first, save(file), allowed = { false })
                    assertTrue("$name: ${off.outcomes}", off.outcomes.isEmpty())
                    assertFalse("$name: nothing saved", file.exists())
                }
                withContext(model) { ctx ->
                    // A Stop that came first: it neither saves nor loads.
                    LlamaCppJni.nativeCancelGeneration(ctx)
                    val stopped = run(ctx, model, first, save(file))
                    assertEquals(GenerationStop.STOPPED, stopped.stop)
                    assertFalse("$name: nothing saved", file.exists())
                    LlamaCppJni.nativeResetCancel(ctx)
                    assertEquals(listOf(PromptStartOutcome.SAVED), run(ctx, model, first, save(file)).outcomes)
                }
                withContext(model) { ctx ->
                    LlamaCppJni.nativeCancelGeneration(ctx)
                    assertTrue("$name: a Stop loads nothing", run(ctx, model, second, load(file)).outcomes.isEmpty())
                    LlamaCppJni.nativeResetCancel(ctx)
                    val off = run(ctx, model, second, load(file), allowed = { false })
                    assertTrue("$name: turned off, nothing is loaded", off.outcomes.isEmpty())
                    assertEquals(0, off.stats.reusedTokens)
                    assertTrue("$name: and the file is kept for when it is on", file.isFile)
                }
            }
        }
    }
}
