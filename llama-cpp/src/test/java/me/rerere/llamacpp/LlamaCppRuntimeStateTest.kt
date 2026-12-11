package me.rerere.llamacpp

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class LlamaCppRuntimeStateTest {

    @get:Rule
    val files = TemporaryFolder()

    /**
     * Fake with no native library involved: [generate] normally returns one fixed piece
     * immediately, but a test can install [blockOnGenerate] to hold it open on a
     * background thread, which is what the concurrency tests below need to observe state
     * while a generation is still "running".
     */
    private class FakeNative(model: FakeModel = FakeModel()) : LlamaCppNative by NoopNative(model) {
        var loadedPath: String? = null
        var freedModel = false
        var freedContext = false
        var createdCtx: Int = 0
        var cancelledHandle: Long? = null
        var blockOnGenerate: (() -> Unit)? = null

        override fun loadModel(path: String, onProgress: (Float) -> Unit): Long { loadedPath = path; return 1L }
        override fun freeModel(handle: Long) { freedModel = true }
        override fun createContext(
            modelHandle: Long, nCtx: Int, nBatch: Int, nUBatch: Int,
            cacheTypeK: String, cacheTypeV: String, nThreads: Int, checkpoints: Boolean,
        ): Long { createdCtx = nCtx; return 2L }
        override fun freeContext(handle: Long) { freedContext = true }
        override fun cancelGeneration(handle: Long) { cancelledHandle = handle }
        override fun generate(
            ctxHandle: Long, modelHandle: Long, appliedTemplateJson: String, maxTokens: Int,
            onProgress: (done: Int, total: Int) -> Unit, onStats: (GenerationStats) -> Unit,
            onPiece: (String) -> Boolean,
        ): GenerationStop {
            blockOnGenerate?.invoke()
            onPiece("hi")
            return GenerationStop.END
        }
    }

    @Test
    fun `the context is created with exactly the planned size`() = runBlocking {
        val native = FakeNative()
        val runtime = LlamaCppRuntime(native)
        val plan = runtime.load("/tmp/m.gguf", emptyList(), 0, { 12_000_000_000L })
        assertEquals(
            "the engine must be created with the planned context, not some other number",
            plan.nCtx, native.createdCtx,
        )
        runtime.unload()
    }

    @Test
    fun `a context cap reaches the engine and the plan is announced before the weights load`() = runBlocking {
        val native = FakeNative()
        val runtime = LlamaCppRuntime(native)
        var announcedBeforeCreate: Int? = null
        val plan = runtime.load(
            "/tmp/m.gguf", emptyList(), 0, { 12_000_000_000L },
            maxContext = 8192,
            onPlanned = { planned ->
                // The load guard is armed here: before the weights and the context, the
                // allocations that can get the app killed for memory.
                announcedBeforeCreate = if (native.loadedPath == null && native.createdCtx == 0) planned.nCtx else -1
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
        runtime.load("/tmp/m.gguf", emptyList(), 0, { 12_000_000_000L })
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
        runtime.load("/tmp/m.gguf", emptyList(), 0, { 12_000_000_000L })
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
        runtime.load("/tmp/m.gguf", emptyList(), 0, { 12_000_000_000L })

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
        runtime.load("/tmp/m.gguf", emptyList(), 0, { 12_000_000_000L })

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
        runtime.load("/tmp/m.gguf", emptyList(), 0, { 12_000_000_000L })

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
        runtime.load("/tmp/other.gguf", emptyList(), 0, { 12_000_000_000L })
        assertFalse("a newly loaded model holds no chat", runtime.holdsChat())
        runtime.unload()
    }

    @Test
    fun `a chat's prompt left unused stops holding the runtime after the idle lapse`() = runBlocking {
        // Nothing unloads this runtime when idle: without the lapse, one chat kept every helper
        // off it for the rest of the process.
        var nowMs = 1_000_000L
        val runtime = LlamaCppRuntime(FakeNative(), clockMs = { nowMs })
        runtime.load("/tmp/m.gguf", emptyList(), 0, { 12_000_000_000L })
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
        runtime.load("/tmp/m.gguf", emptyList(), 0, { 12_000_000_000L })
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
        runtime.load("/tmp/m.gguf", emptyList(), 0, { 12_000_000_000L })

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

    // the end of a generation ---------------------------------------------------------------

    @Test
    fun `onEnd runs before the model can be unloaded, with how the generation ended`() = runBlocking {
        val native = FakeNative()
        val runtime = LlamaCppRuntime(native)
        runtime.load("/tmp/m.gguf", emptyList(), 0, { 12_000_000_000L })
        val inOnEnd = CountDownLatch(1)
        val leaveOnEnd = CountDownLatch(1)
        var endedWith: GenerationStop? = null
        var modelFreedDuringOnEnd: Boolean? = null

        val worker = thread(name = "generation-with-a-final-step") {
            runtime.generate("{}", 8, onEnd = { stop ->
                endedWith = stop
                inOnEnd.countDown()
                leaveOnEnd.await(5, TimeUnit.SECONDS)
                modelFreedDuringOnEnd = native.freedModel
            }) { true }
        }
        assertTrue(inOnEnd.await(5, TimeUnit.SECONDS))
        val unloadJob = launch(Dispatchers.IO) { runtime.unload() }
        // The unload waits for onEnd: give it every chance to run first.
        Thread.sleep(200)
        leaveOnEnd.countDown()
        worker.join(5_000)
        unloadJob.join()

        assertEquals(GenerationStop.END, endedWith)
        assertEquals("the model was still loaded while onEnd ran", false, modelFreedDuringOnEnd)
        assertTrue("and freed once the generation was over", native.freedModel)
    }

    @Test
    fun `a generation a Stop kept from starting still ends through onEnd`() = runBlocking {
        val runtime = LlamaCppRuntime(FakeNative())
        runtime.load("/tmp/m.gguf", emptyList(), 0, { 12_000_000_000L })
        val generation = runtime.newGeneration()
        runtime.cancelGeneration(generation)
        var endedWith: GenerationStop? = null

        val stop = runtime.generate("{}", 8, generation = generation, onEnd = { endedWith = it }) { true }

        assertEquals(GenerationStop.STOPPED, stop)
        assertEquals(GenerationStop.STOPPED, endedWith)
        runtime.unload()
    }

    // the generation thread and its threadpool ----------------------------------------------

    @Test
    fun `a generation computes on the runtime's own thread, never on the caller's`() = runBlocking {
        // ggml pins the thread that computes on a threadpool to the pool's cores. Computed on the
        // caller's thread (often a shared I/O pool thread), that thread would leave pinned to one
        // fast core and keep that placement for every task it runs afterwards.
        val pinned = Collections.synchronizedSet(mutableSetOf<Thread>())
        val native = object : LlamaCppNative by NoopNative() {
            override fun createThreadpool(nThreads: Int, cores: IntArray) = 9L
            override fun generate(
                ctxHandle: Long, modelHandle: Long, appliedTemplateJson: String, maxTokens: Int,
                onProgress: (done: Int, total: Int) -> Unit, onStats: (GenerationStats) -> Unit,
                onPiece: (String) -> Boolean,
            ): GenerationStop {
                pinned += Thread.currentThread()
                return GenerationStop.END
            }
        }
        val runtime = LlamaCppRuntime(native, fastCores = listOf(4, 5, 6, 7))
        runtime.load("/tmp/m.gguf", emptyList(), 0, { 12_000_000_000L }, threads = 4)
        val caller = Thread.currentThread()

        runtime.generate("{}", 8) { true }
        var otherCaller: Thread? = null
        thread(name = "another-caller") {
            otherCaller = Thread.currentThread()
            runtime.generate("{}", 8) { true }
        }.join(5_000)
        runtime.generate("{}", 8) { true }

        assertEquals("every generation computed on one thread", 1, pinned.size)
        assertFalse("the caller's thread was never pinned", caller in pinned)
        assertFalse("nor another caller's", otherCaller!! in pinned)
        assertNotEquals(caller, pinned.single())
        runtime.unload()
    }

    /** Records the threadpool's life among the other native calls. */
    private class PoolNative(private val pool: Long) : LlamaCppNative by NoopNative() {
        val events = Collections.synchronizedList(mutableListOf<String>())
        override fun loadModel(path: String, onProgress: (Float) -> Unit): Long { events += "load model"; return 1L }
        override fun createContext(
            modelHandle: Long, nCtx: Int, nBatch: Int, nUBatch: Int,
            cacheTypeK: String, cacheTypeV: String, nThreads: Int, checkpoints: Boolean,
        ): Long { events += "create context ($nThreads threads)"; return 2L }
        override fun createThreadpool(nThreads: Int, cores: IntArray): Long {
            events += "create pool ($nThreads threads on ${cores.toList()})"
            return pool
        }
        override fun attachThreadpool(ctxHandle: Long, pool: Long) { events += "attach pool $pool to context $ctxHandle" }
        override fun generate(
            ctxHandle: Long, modelHandle: Long, appliedTemplateJson: String, maxTokens: Int,
            onProgress: (done: Int, total: Int) -> Unit, onStats: (GenerationStats) -> Unit,
            onPiece: (String) -> Boolean,
        ): GenerationStop { events += "generate"; return GenerationStop.END }
        override fun pauseThreadpool(pool: Long) { events += "pause pool $pool" }
        override fun freeContext(handle: Long) { events += "free context" }
        override fun freeThreadpool(pool: Long) { events += "free pool $pool" }
        override fun freeModel(handle: Long) { events += "free model" }
    }

    @Test
    fun `the threadpool is made on the fast cores at load, paused after each generation and freed after the context`() = runBlocking {
        val native = PoolNative(pool = 9L)
        val runtime = LlamaCppRuntime(native, fastCores = listOf(4, 5, 6, 7))
        runtime.load("/tmp/m.gguf", emptyList(), 0, { 12_000_000_000L }, threads = 4)
        runtime.generate("{}", 8) { true }
        runtime.generate("{}", 8) { true }
        runtime.unload()

        assertEquals(
            listOf(
                "load model",
                "create context (4 threads)",
                "create pool (4 threads on [4, 5, 6, 7])",
                "attach pool 9 to context 2",
                "generate", "pause pool 9",
                "generate", "pause pool 9",
                "free context", "free pool 9", "free model",
            ),
            native.events,
        )
    }

    @Test
    fun `without a threadpool from the CPU backend nothing is attached, paused or freed`() = runBlocking {
        val native = PoolNative(pool = 0L)
        val runtime = LlamaCppRuntime(native, fastCores = emptyList())
        runtime.load("/tmp/m.gguf", emptyList(), 0, { 12_000_000_000L }, threads = 4)
        runtime.generate("{}", 8) { true }
        runtime.unload()

        assertEquals(
            listOf(
                "load model", "create context (4 threads)", "create pool (4 threads on [])",
                "generate",
                "free context", "free model",
            ),
            native.events,
        )
    }

    @Test
    fun `a failed generation still pauses the threadpool`() = runBlocking {
        val native = object : LlamaCppNative by NoopNative() {
            var paused = 0
            override fun createThreadpool(nThreads: Int, cores: IntArray) = 9L
            override fun pauseThreadpool(pool: Long) { paused++ }
            override fun generate(
                ctxHandle: Long, modelHandle: Long, appliedTemplateJson: String, maxTokens: Int,
                onProgress: (done: Int, total: Int) -> Unit, onStats: (GenerationStats) -> Unit,
                onPiece: (String) -> Boolean,
            ): GenerationStop = error("prompt does not fit the context: 9000 tokens")
        }
        val runtime = LlamaCppRuntime(native)
        runtime.load("/tmp/m.gguf", emptyList(), 0, { 12_000_000_000L })

        val error = runCatching { runtime.generate("{}", 8) { true } }.exceptionOrNull()

        assertEquals("the failure reaches the caller as it was", "prompt does not fit the context: 9000 tokens", error?.message)
        assertEquals(1, native.paused)
        assertTrue("and the runtime is free again", runCatching { runtime.applyTemplate("{}") }.isSuccess)
        runtime.unload()
    }

    // dry runs -------------------------------------------------------------------------------

    @Test
    fun `a file is measured once per version, whatever asks`() = runBlocking {
        val model = FakeModel()
        val runtime = LlamaCppRuntime(FakeNative(model))
        val file = files.newFile("vela.gguf").apply { writeText("first version") }

        runtime.plannedContextTokens(file.path, 12_000_000_000L)
        runtime.plannedContextTokens(file.path, 6_000_000_000L)
        runtime.load(file.path, emptyList(), 0, { 12_000_000_000L })
        assertEquals("two dry runs for all three", 2, model.measured.size)

        file.writeText("a second version, longer than the first")
        runtime.plannedContextTokens(file.path, 12_000_000_000L)
        assertEquals("a changed file is measured again", 4, model.measured.size)
        runtime.unload()
    }

    @Test
    fun `a file whose dry run fails is not loaded, and its size is unknown`() = runBlocking {
        val native = object : LlamaCppNative by NoopNative() {
            var loads = 0
            override fun measureMemory(
                path: String, nCtx: Int, nBatch: Int, nUBatch: Int, cacheTypeK: String, cacheTypeV: String, checkpoints: Boolean,
            ): MemoryMeasure? = null
            override fun loadModel(path: String, onProgress: (Float) -> Unit): Long { loads++; return 1L }
        }
        val runtime = LlamaCppRuntime(native)

        assertNull(runtime.plannedContextTokens("/models/not-a-model.gguf", 12_000_000_000L))
        val error = runCatching { runtime.load("/models/not-a-model.gguf", emptyList(), 0, { 12_000_000_000L }) }.exceptionOrNull()
        assertEquals("failed to load model: /models/not-a-model.gguf", error?.message)
        assertEquals("nothing was read", 0, native.loads)
    }

    @Test
    fun `the loaded model's architecture comes from its dry run and goes with an unload`() = runBlocking {
        val runtime = LlamaCppRuntime(FakeNative(FakeModel(architecture = "spark2_5")))
        assertNull(runtime.architecture)
        runtime.load("/tmp/spark.gguf", emptyList(), 0, { 12_000_000_000L })
        assertEquals("spark2_5", runtime.architecture)
        runtime.unload()
        assertNull(runtime.architecture)
    }

    // the reply's reserve ----------------------------------------------------------------------

    @Test
    fun `the input budget follows the reply cap of the latest request`() = runBlocking {
        val runtime = LlamaCppRuntime(FakeNative(FakeModel(nCtxTrain = 4096)))
        runtime.load("/tmp/m.gguf", emptyList(), 0, { 12_000_000_000L })
        assertEquals(ContextPlanner.inputTokenBudget(4096), runtime.inputBudgetTokens())

        runtime.replan(emptyList(), 0, replyTokens = 64)
        assertEquals(4096 - 320 - 750, runtime.inputBudgetTokens())
        assertEquals((4096 - 320 - 750) * ContextPlanner.BYTES_PER_TOKEN, runtime.inputBudgetBytes())
        runtime.unload()
    }
}
