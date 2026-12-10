package me.rerere.llamacpp

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * "Test speed": a fixed prompt of about 512 tokens read with a fresh start, 64 tokens written
 * greedily, as a helper's generation; refused while a chat runs; stopped by its caller.
 */
class SpeedTestTest {

    /** Counts a prompt as its text's length over four plus a fixed 20 for the template, and
     *  reports a read of 10 s and a write of 8 s. */
    private class BenchNative : LlamaCppNative by NoopNative() {
        val requests: MutableList<JSONObject> = Collections.synchronizedList(mutableListOf())
        val templateThreads: MutableList<Thread> = Collections.synchronizedList(mutableListOf())
        var generations = 0
        var loading: CountDownLatch? = null
        var holdLoad: CountDownLatch? = null
        var onLoad: () -> Unit = {}

        override fun loadModel(path: String, onProgress: (Float) -> Unit): Long {
            loading?.countDown()
            holdLoad?.await(10, TimeUnit.SECONDS)
            onLoad()
            return 1L
        }
        var generatedTokens: Int? = null
        var readTokens: Int? = null
        var cancels = 0
        var started: CountDownLatch? = null
        var hold: CountDownLatch? = null

        override fun applyTemplate(modelHandle: Long, requestJson: String): String {
            val request = JSONObject(requestJson)
            requests += request
            templateThreads += Thread.currentThread()
            val text = request.getJSONArray("messages").getJSONObject(0).getString("content")
            return JSONObject().put("prompt", text).put("prompt_tokens", 20 + text.length / 4).toString()
        }

        override fun generate(
            ctxHandle: Long, modelHandle: Long, appliedTemplateJson: String, maxTokens: Int,
            onProgress: (done: Int, total: Int) -> Unit, onStats: (GenerationStats) -> Unit,
            onPiece: (String) -> Boolean,
        ): GenerationStop {
            generatedTokens = maxTokens
            generations++
            val tokens = JSONObject(appliedTemplateJson).getInt("prompt_tokens")
            readTokens = tokens
            started?.countDown()
            hold?.let { latch ->
                latch.await(10, TimeUnit.SECONDS)
                onStats(GenerationStats(tokens, 0, 1_000, 0, 0))
                return GenerationStop.STOPPED
            }
            onStats(GenerationStats(promptTokens = tokens, reusedTokens = 4, promptMs = 10_000, decodedTokens = maxTokens, decodeMs = 8_000))
            repeat(maxTokens) { if (!onPiece("x")) return GenerationStop.STOPPED }
            return GenerationStop.LENGTH
        }

        override fun cancelGeneration(handle: Long) {
            cancels++
            hold?.countDown()
        }
    }

    private suspend fun loaded(native: LlamaCppNative): LlamaCppRuntime =
        LlamaCppRuntime(native).also { it.load("/m/spark.gguf", emptyList(), 0, { 12_000_000_000L }) }

    @Test
    fun `it reads about 512 tokens and writes 64 greedily, as a helper`() = runBlocking {
        val native = BenchNative()
        val runtime = loaded(native)
        var firstPieces = 0

        val stats = LlamaCppProvider.runSpeedTest(runtime, opening = "Speed test 1.", onFirstPiece = { firstPieces++ })

        val read = native.readTokens!!
        assertTrue("about 512 tokens: $read", abs(read - LlamaCppProvider.SPEED_TEST_PROMPT_TOKENS) <= 60)
        assertEquals(LlamaCppProvider.SPEED_TEST_REPLY_TOKENS, native.generatedTokens)
        val request = native.requests.last()
        assertEquals("greedy", 0.0, request.getDouble("temperature"), 0.0)
        assertEquals(1, request.getInt("top_k"))
        assertFalse("no tools", request.has("tools"))
        assertTrue("it opens with the fresh line", request.getJSONArray("messages").getJSONObject(0).getString("content").startsWith("Speed test 1."))
        assertEquals(1, firstPieces)
        assertFalse("a speed test is no chat: it keeps no chat's prompt warm", runtime.holdsChat())
        assertEquals(read, stats.promptTokens)
        runtime.unload()
    }

    @Test
    fun `its prompt is templated off the caller's thread`() = runBlocking {
        val native = BenchNative()
        val runtime = loaded(native)
        val caller = Thread.currentThread()
        LlamaCppProvider.runSpeedTest(runtime, opening = "Speed test.")
        assertTrue(native.templateThreads.isNotEmpty())
        assertTrue("templated on ${native.templateThreads}", native.templateThreads.none { it === caller })
        runtime.unload()
    }

    @Test
    fun `a test stopped while its model loads leaves the load guard disarmed`() = runBlocking {
        val native = BenchNative().apply {
            loading = CountDownLatch(1)
            holdLoad = CountDownLatch(1)
        }
        val runtime = LlamaCppRuntime(native)
        var armed = false
        val test = async(Dispatchers.Default) {
            LlamaCppProvider.speedTestUnder(
                runtime, Mutex(),
                load = {
                    withContext(Dispatchers.IO) {
                        runtime.load("/m/spark.gguf", emptyList(), 0, { 12_000_000_000L }, onPlanned = { armed = true })
                    }
                },
                opening = "Speed test.",
                onEnd = { armed = false },
            )
        }
        assertTrue(native.loading!!.await(10, TimeUnit.SECONDS))
        test.cancel()
        // The blocking load finishes and arms the guard; the cancel shows only after it.
        native.holdLoad!!.countDown()
        try {
            withTimeout(10_000) { test.await() }
            fail("the test was stopped")
        } catch (expected: CancellationException) {
            assertFalse("disarmed however the load ended", armed)
            assertEquals("nothing was read", 0, native.generations)
        }
        runtime.unload()
    }

    @Test
    fun `a chat that starts while the model loads goes first`() = runBlocking {
        val native = BenchNative()
        val runtime = LlamaCppRuntime(native)
        var ended = 0
        native.onLoad = { runtime.chatStarted() }
        try {
            LlamaCppProvider.speedTestUnder(
                runtime, Mutex(),
                load = { runtime.load("/m/spark.gguf", emptyList(), 0, { 12_000_000_000L }) },
                opening = "Speed test.",
                onEnd = { ended++ },
            )
            fail("a chat started")
        } catch (expected: ChatInProgressException) {
            assertEquals("nothing was read", 0, native.generations)
            assertEquals(1, ended)
        }
        runtime.chatEnded()
        runtime.unload()
    }

    @Test
    fun `deleting the loaded model unloads it first, and a chat keeps it`() = runBlocking {
        val native = BenchNative()
        val runtime = loaded(native)
        val loadedPath = java.util.concurrent.atomic.AtomicReference<String?>("/m/spark.gguf")
        val lock = Mutex()
        var deletedWhileLoaded: Boolean? = null

        runtime.chatStarted()
        try {
            LlamaCppProvider.deleteUnder(runtime, loadedPath, lock, "/m/spark.gguf") { deletedWhileLoaded = true }
            fail("a chat is replying")
        } catch (expected: ChatInProgressException) {
            assertEquals(null, deletedWhileLoaded)
            assertEquals("/m/spark.gguf", runtime.loadedModelPath)
        }
        runtime.chatEnded()

        LlamaCppProvider.deleteUnder(runtime, loadedPath, lock, "/m/other.gguf") { }
        assertEquals("another model's delete leaves this one loaded", "/m/spark.gguf", runtime.loadedModelPath)

        LlamaCppProvider.deleteUnder(runtime, loadedPath, lock, "/m/spark.gguf") {
            deletedWhileLoaded = runtime.loadedModelPath != null
        }
        assertEquals(false, deletedWhileLoaded)
        assertEquals(null, loadedPath.get())
    }

    @Test
    fun `each test opens with its own line, so a second one is not served by the cache`() = runBlocking {
        val native = BenchNative()
        val runtime = loaded(native)
        LlamaCppProvider.runSpeedTest(runtime, opening = "Speed test 1.")
        val first = native.requests.last().toString()
        LlamaCppProvider.runSpeedTest(runtime, opening = "Speed test 2.")
        assertNotEquals(first, native.requests.last().toString())
        runtime.unload()
    }

    @Test
    fun `the result is the tokens read past the cache's and written, and how fast`() {
        val result = LlamaCppProvider.speedOf(GenerationStats(promptTokens = 516, reusedTokens = 4, promptMs = 10_000, decodedTokens = 64, decodeMs = 8_000))
        assertEquals(512, result.promptTokens)
        assertEquals(51.2, result.promptTokensPerSecond, 1e-9)
        assertEquals(64, result.replyTokens)
        assertEquals(8.0, result.replyTokensPerSecond, 1e-9)
        assertEquals("nothing timed: no speed", 0.0, LlamaCppProvider.speedOf(GenerationStats(10, 0, 0, 0, 0)).promptTokensPerSecond, 0.0)
    }

    @Test
    fun `it is refused while a chat is generating, before and after the lock`() = runBlocking {
        val native = BenchNative()
        val runtime = loaded(native)
        val lock = Mutex()
        var loads = 0

        runtime.chatStarted()
        try {
            LlamaCppProvider.speedTestUnder(runtime, lock, load = { loads++ }, opening = "Speed test.")
            fail("a chat is generating")
        } catch (expected: ChatInProgressException) {
            assertEquals("nothing was loaded or read", 0, loads)
        }
        runtime.chatEnded()

        // A chat that started while the test waited for the lock goes first.
        lock.lock()
        val waiting = async(Dispatchers.Default) {
            runCatching { LlamaCppProvider.speedTestUnder(runtime, lock, load = { loads++ }, opening = "Speed test.") }
        }
        runtime.chatStarted()
        lock.unlock()
        assertTrue(waiting.await().exceptionOrNull() is ChatInProgressException)
        runtime.chatEnded()
        assertEquals(0, loads)

        val (stats, fixedMs) = LlamaCppProvider.speedTestUnder(runtime, lock, load = { loads++ }, opening = "Speed test.")
        assertEquals("with no chat it loads and runs", 1, loads)
        assertEquals(LlamaCppProvider.SPEED_TEST_REPLY_TOKENS, stats.decodedTokens)
        assertTrue(fixedMs >= 0)
        runtime.unload()
    }

    @Test
    fun `stopping the caller stops the generation`() = runBlocking {
        val native = BenchNative().apply {
            started = CountDownLatch(1)
            hold = CountDownLatch(1)
        }
        val runtime = loaded(native)
        val test = async(Dispatchers.Default) { LlamaCppProvider.runSpeedTest(runtime, opening = "Speed test.") }
        assertTrue(native.started!!.await(10, TimeUnit.SECONDS))
        test.cancel()
        try {
            withTimeout(10_000) { test.await() }
            fail("the test was stopped")
        } catch (expected: CancellationException) {
            assertEquals("the running generation was told to stop", 1, native.cancels)
        }
        runtime.unload()
    }
}
