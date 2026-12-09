package me.rerere.llamacpp

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class LlamaCppRuntimeStateTest {

    /**
     * Fake with no native library involved: [generate] normally returns one fixed piece
     * immediately, but a test can install [blockOnGenerate] to hold it open on a
     * background thread, which is what the concurrency tests below need to observe state
     * while a generation is still "running".
     */
    private class FakeNative : LlamaCppNative {
        var loadedPath: String? = null
        var freedModel = false
        var freedContext = false
        var createdCtx: Int = 0
        var cancelledHandle: Long? = null
        var blockOnGenerate: (() -> Unit)? = null

        override fun loadModel(path: String, onProgress: (Float) -> Unit): Long { loadedPath = path; return 1L }
        override fun freeModel(handle: Long) { freedModel = true }
        override fun modelInfo(handle: Long): String = """
            {"n_layers":26,"n_embd":2048,"n_head_kv":4,"n_embd_head_k":256,
             "n_embd_head_v":256,"n_vocab":262144,"n_ctx_train":32768,
             "sliding_window":0,"weights_bytes":2600000000}
        """.trimIndent()
        override fun createContext(
            modelHandle: Long, nCtx: Int, nBatch: Int, nUBatch: Int,
            cacheTypeK: String, cacheTypeV: String, nThreads: Int,
        ): Long { createdCtx = nCtx; return 2L }
        override fun freeContext(handle: Long) { freedContext = true }
        override fun cancelGeneration(handle: Long) { cancelledHandle = handle }
        override fun applyTemplate(modelHandle: Long, requestJson: String): String = "{}"
        override fun generate(
            ctxHandle: Long, modelHandle: Long, appliedTemplateJson: String, maxTokens: Int,
            onProgress: (done: Int, total: Int) -> Unit, onStats: (GenerationStats) -> Unit,
            onPiece: (String) -> Boolean,
        ): GenerationStop {
            blockOnGenerate?.invoke()
            onPiece("hi")
            return GenerationStop.END
        }
        override fun parseChat(text: String, isPartial: Boolean, appliedTemplateJson: String): String = "{}"
    }

    @Test
    fun `the context is created with exactly the planned size`() = runBlocking {
        val native = FakeNative()
        val runtime = LlamaCppRuntime(native)
        val plan = runtime.load("/tmp/m.gguf", emptyList(), 0, 12_000_000_000L)
        assertEquals(
            "the engine must be created with the planned context, not some other number",
            plan.nCtx, native.createdCtx,
        )
        runtime.unload()
    }

    @Test
    fun `a context cap reaches the engine and the plan is announced before the context exists`() = runBlocking {
        val native = FakeNative()
        val runtime = LlamaCppRuntime(native)
        var announcedBeforeCreate: Int? = null
        val plan = runtime.load(
            "/tmp/m.gguf", emptyList(), 0, 12_000_000_000L,
            maxContext = 8192,
            onPlanned = { planned ->
                // The load guard is armed here: before the context allocation that can get the
                // app killed for memory.
                announcedBeforeCreate = if (native.createdCtx == 0) planned.nCtx else -1
            },
        )
        assertEquals(8192, plan.nCtx)
        assertEquals(8192, native.createdCtx)
        assertEquals(8192, announcedBeforeCreate)
        runtime.unload()
    }

    @Test
    fun `unload releases both handles`() = runBlocking {
        val native = FakeNative()
        val runtime = LlamaCppRuntime(native)
        runtime.load("/tmp/m.gguf", emptyList(), 0, 12_000_000_000L)
        runtime.unload()
        assertTrue("context must be freed", native.freedContext)
        assertTrue("model must be freed", native.freedModel)
    }

    @Test
    fun `generating without a loaded model fails loudly`() {
        val runtime = LlamaCppRuntime(FakeNative())
        val error = runCatching {
            runtime.generate("{}", 8) { true }
        }.exceptionOrNull()
        assertTrue("expected IllegalStateException, got $error", error is IllegalStateException)
    }

    @Test
    fun `applying a template without a loaded model fails loudly`() {
        val runtime = LlamaCppRuntime(FakeNative())
        val error = runCatching { runtime.applyTemplate("{}") }.exceptionOrNull()
        assertTrue("expected IllegalStateException, got $error", error is IllegalStateException)
    }

    @Test
    fun `cancelGeneration forwards to native on the loaded context handle`() = runBlocking {
        val native = FakeNative()
        val runtime = LlamaCppRuntime(native)
        runtime.load("/tmp/m.gguf", emptyList(), 0, 12_000_000_000L)
        runtime.cancelGeneration()
        assertEquals(2L, native.cancelledHandle)
        runtime.unload()
    }

    @Test
    fun `cancelGeneration is a harmless no-op when nothing is loaded`() {
        val native = FakeNative()
        LlamaCppRuntime(native).cancelGeneration()
        assertTrue("nothing was loaded, so native must never see a cancel", native.cancelledHandle == null)
    }

    @Test
    fun `a second generation is refused while one is already running`() = runBlocking {
        val native = FakeNative()
        val runtime = LlamaCppRuntime(native)
        runtime.load("/tmp/m.gguf", emptyList(), 0, 12_000_000_000L)

        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        native.blockOnGenerate = { started.countDown(); release.await() }

        val worker = thread(name = "first-generation") { runtime.generate("{}", 8) { true } }
        assertTrue("first generation must start", started.await(5, TimeUnit.SECONDS))

        val error = runCatching { runtime.generate("{}", 8) { true } }.exceptionOrNull()
        assertTrue("expected IllegalStateException, got $error", error is IllegalStateException)

        release.countDown()
        worker.join(5_000)
        runtime.unload()
    }

    @Test
    fun `applyTemplate is refused while a generation is already running`() = runBlocking {
        val native = FakeNative()
        val runtime = LlamaCppRuntime(native)
        runtime.load("/tmp/m.gguf", emptyList(), 0, 12_000_000_000L)

        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        native.blockOnGenerate = { started.countDown(); release.await() }

        val worker = thread(name = "generation-under-apply-template") {
            runtime.generate("{}", 8) { true }
        }
        assertTrue("generation must start", started.await(5, TimeUnit.SECONDS))

        // applyTemplate must not be allowed to read the model handle while generate() is
        // inside native code, since a concurrent unload() would otherwise be free to run
        // right after and free the handle out from under it.
        val error = runCatching { runtime.applyTemplate("{}") }.exceptionOrNull()
        assertTrue("expected IllegalStateException, got $error", error is IllegalStateException)

        release.countDown()
        worker.join(5_000)
        runtime.unload()
    }

    @Test
    fun `holdsChat covers a chat request from before its model load to its end`() {
        val runtime = LlamaCppRuntime(FakeNative())
        assertFalse(runtime.holdsChat())
        runtime.chatStarted()
        assertTrue("a chat still loading its model holds the runtime", runtime.holdsChat())
        runtime.chatEnded()
        assertFalse("a chat that never generated leaves nothing warm", runtime.holdsChat())
    }

    @Test
    fun `holdsChat stays true through a chat generation and after it until a helper generates`() = runBlocking {
        val native = FakeNative()
        val runtime = LlamaCppRuntime(native)
        runtime.load("/tmp/m.gguf", emptyList(), 0, 12_000_000_000L)

        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        native.blockOnGenerate = { started.countDown(); release.await() }
        val worker = thread(name = "chat-generation") { runtime.generate("{}", 8, chat = true) { true } }
        assertTrue("chat generation must start", started.await(5, TimeUnit.SECONDS))
        assertTrue("a running chat holds the runtime, seen from another thread", runtime.holdsChat())
        release.countDown()
        worker.join(5_000)
        assertTrue("its prompt stays warm for the next turn", runtime.holdsChat())

        native.blockOnGenerate = null
        runtime.generate("{}", 8) { true }
        assertFalse("a helper's generation replaced the chat's prompt", runtime.holdsChat())

        runtime.generate("{}", 8, chat = true) { true }
        runtime.load("/tmp/other.gguf", emptyList(), 0, 12_000_000_000L)
        assertFalse("a newly loaded model holds no chat", runtime.holdsChat())
        runtime.unload()
    }

    @Test
    fun `a chat's prompt left unused stops holding the runtime after the idle lapse`() = runBlocking {
        // Nothing unloads this runtime when idle: without the lapse, one chat kept every helper
        // off it for the rest of the process.
        var nowMs = 1_000_000L
        val runtime = LlamaCppRuntime(FakeNative(), clockMs = { nowMs })
        runtime.load("/tmp/m.gguf", emptyList(), 0, 12_000_000_000L)
        runtime.chatStarted()
        runtime.generate("{}", 8, chat = true) { true }
        runtime.chatEnded()

        nowMs += CHAT_HOLD_IDLE_MS - 1
        assertTrue("still warm just before the lapse", runtime.holdsChat())
        nowMs += 1
        assertFalse("lapsed", runtime.holdsChat())

        runtime.chatStarted()
        assertTrue("a new chat request holds it again at once", runtime.holdsChat())
        runtime.chatEnded()
        runtime.unload()
    }

    @Test
    fun `generate passes prompt progress on, keeps the last stats and returns how it ended`() = runBlocking {
        val stats = GenerationStats(promptTokens = 900, reusedTokens = 640, promptMs = 1_200, decodedTokens = 42, decodeMs = 3_000)
        val native = object : LlamaCppNative by NoopNative() {
            override fun modelInfo(handle: Long): String = FakeNative().modelInfo(handle)
            override fun generate(
                ctxHandle: Long, modelHandle: Long, appliedTemplateJson: String, maxTokens: Int,
                onProgress: (done: Int, total: Int) -> Unit, onStats: (GenerationStats) -> Unit,
                onPiece: (String) -> Boolean,
            ): GenerationStop {
                onProgress(768, 900)
                onProgress(900, 900)
                onPiece("hi")
                onStats(stats)
                return GenerationStop.LENGTH
            }
        }
        val runtime = LlamaCppRuntime(native)
        runtime.load("/tmp/m.gguf", emptyList(), 0, 12_000_000_000L)
        assertNull("no generation has run", runtime.lastStats)

        val progress = mutableListOf<Pair<Int, Int>>()
        val stop = runtime.generate("{}", 8, onProgress = { done, total -> progress += done to total }) { true }

        assertEquals(GenerationStop.LENGTH, stop)
        assertEquals(listOf(768 to 900, 900 to 900), progress)
        assertEquals(stats, runtime.lastStats)
        runtime.unload()
    }

    @Test
    fun `templateSupportsThinking asks native code about the file, with no model loaded`() {
        val native = object : LlamaCppNative by NoopNative() {
            override fun templateSupportsThinking(modelPath: String): Boolean? = when (modelPath) {
                "/models/thinker.gguf" -> true
                "/models/plain.gguf" -> false
                else -> null
            }
        }
        val runtime = LlamaCppRuntime(native)
        assertEquals(true, runtime.templateSupportsThinking("/models/thinker.gguf"))
        assertEquals(false, runtime.templateSupportsThinking("/models/plain.gguf"))
        assertNull(runtime.templateSupportsThinking("/models/unreadable.gguf"))
    }

    @Test
    fun `unload does not free handles while a generation is still running`() = runBlocking {
        val native = FakeNative()
        val runtime = LlamaCppRuntime(native)
        runtime.load("/tmp/m.gguf", emptyList(), 0, 12_000_000_000L)

        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        native.blockOnGenerate = { started.countDown(); release.await() }

        val worker = thread(name = "generation-under-unload") { runtime.generate("{}", 8) { true } }
        assertTrue("generation must start", started.await(5, TimeUnit.SECONDS))

        val unloadFinished = CountDownLatch(1)
        val unloadJob = launch(Dispatchers.IO) {
            runtime.unload()
            unloadFinished.countDown()
        }

        // unload must not complete - and therefore must not free anything - while the
        // worker above is still inside generate().
        assertFalse(
            "unload must still be waiting on the running generation",
            unloadFinished.await(300, TimeUnit.MILLISECONDS),
        )
        assertFalse("context must not be freed while generation is still running", native.freedContext)
        assertFalse("model must not be freed while generation is still running", native.freedModel)

        release.countDown()
        worker.join(5_000)
        assertTrue("unload must complete once the generation is done", unloadFinished.await(5, TimeUnit.SECONDS))
        unloadJob.join()

        assertTrue(native.freedContext)
        assertTrue(native.freedModel)
    }
}
