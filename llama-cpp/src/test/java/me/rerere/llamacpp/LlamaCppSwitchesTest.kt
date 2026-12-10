package me.rerere.llamacpp

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.atomic.AtomicReference

/**
 * The owner's llama.cpp switches reach native code: checkpoints off is the state before them (no
 * checkpoint room, a full window cache, nothing checkpointed), and pinning off names no core, so
 * the threadpool is neither masked nor strict. A model loaded with other switches loads again.
 */
class LlamaCppSwitchesTest {

    /** Records what each switch-bearing native call was given. */
    private class SwitchNative(model: FakeModel) : LlamaCppNative by NoopNative(model) {
        private val fake = model
        val measuredWith: MutableList<Boolean> = Collections.synchronizedList(mutableListOf())
        var contextCheckpoints: Boolean? = null
        var poolCores: List<Int>? = null
        var loads = 0

        override fun loadModel(path: String, onProgress: (Float) -> Unit): Long {
            loads++
            return 1L
        }

        override fun measureMemory(
            path: String, nCtx: Int, nBatch: Int, nUBatch: Int, cacheTypeK: String, cacheTypeV: String, checkpoints: Boolean,
        ): MemoryMeasure {
            measuredWith += checkpoints
            return fake.measure(nCtx, cacheTypeK)
        }

        override fun createContext(
            modelHandle: Long, nCtx: Int, nBatch: Int, nUBatch: Int, cacheTypeK: String, cacheTypeV: String, nThreads: Int, checkpoints: Boolean,
        ): Long {
            contextCheckpoints = checkpoints
            return 2L
        }

        override fun createThreadpool(nThreads: Int, cores: IntArray): Long {
            poolCores = cores.toList()
            return 9L
        }
    }

    private val plenty = 12_000_000_000L

    /** A sliding-window model whose window cache is checkpointed, like Spark-X2.6. */
    private fun windowModel() = FakeModel(slidingWindow = 512, constantCacheBytes = 18L * 1024 * 1024)

    @Test
    fun `checkpoints off reach the dry runs and the context, and the plan keeps no room for them`() = runBlocking {
        val model = windowModel()
        val native = SwitchNative(model)
        val runtime = LlamaCppRuntime(native, fastCores = listOf(4, 5, 6, 7))

        val off = runtime.load("/m/spark.gguf", emptyList(), 0, { plenty }, settings = LlamaCppLoadSettings(checkpoints = false))
        assertEquals("the context is made without checkpoints", false, native.contextCheckpoints)
        assertTrue("every dry run measured the load without them: ${native.measuredWith}", native.measuredWith.isNotEmpty() && native.measuredWith.none { it })
        assertEquals("no room kept for checkpoints", model.measure(off.nCtx, KvCacheType.F16).residentBytes, off.residentBytes)
        assertEquals(LlamaCppLoadSettings(checkpoints = false), runtime.loadedSettings)

        native.measuredWith.clear()
        val on = runtime.load("/m/spark.gguf", emptyList(), 0, { plenty })
        assertEquals(true, native.contextCheckpoints)
        assertTrue(native.measuredWith.isNotEmpty() && native.measuredWith.all { it })
        assertTrue("with them on the plan keeps their room", on.residentBytes > model.measure(on.nCtx, KvCacheType.F16).residentBytes)
        runtime.unload()
    }

    @Test
    fun `pinning off names no core, so the pool is neither masked nor strict`() = runBlocking {
        val native = SwitchNative(FakeModel())
        val runtime = LlamaCppRuntime(native, fastCores = listOf(4, 5, 6, 7))

        runtime.load("/m/a.gguf", emptyList(), 0, { plenty }, settings = LlamaCppLoadSettings(pinToFastCores = false))
        assertEquals(emptyList<Int>(), native.poolCores)
        assertFalse(runtime.onFastCores(runtime.loadedSettings!!))

        runtime.load("/m/a.gguf", emptyList(), 0, { plenty })
        assertEquals(listOf(4, 5, 6, 7), native.poolCores)
        assertTrue(runtime.onFastCores(runtime.loadedSettings!!))
        runtime.unload()
    }

    /** Hands out a real pool and records the thread each generation ran on. */
    private class ThreadNative : LlamaCppNative by NoopNative() {
        val threads: MutableList<Thread> = Collections.synchronizedList(mutableListOf())
        override fun createThreadpool(nThreads: Int, cores: IntArray): Long = 9L
        override fun generate(
            ctxHandle: Long, modelHandle: Long, appliedTemplateJson: String, maxTokens: Int,
            onProgress: (done: Int, total: Int) -> Unit, onStats: (GenerationStats) -> Unit,
            onPiece: (String) -> Boolean,
        ): GenerationStop {
            threads += Thread.currentThread()
            return GenerationStop.END
        }
    }

    @Test
    fun `turning pinning off gives generations a fresh thread, since ggml never unpins the old one`() = runBlocking {
        val native = ThreadNative()
        val runtime = LlamaCppRuntime(native, fastCores = listOf(4, 5, 6, 7))
        val off = LlamaCppLoadSettings(pinToFastCores = false)

        runtime.load("/m/a.gguf", emptyList(), 0, { plenty })
        runtime.generate("{}", 8) { true }
        runtime.load("/m/a.gguf", emptyList(), 0, { plenty })
        runtime.generate("{}", 8) { true }
        assertEquals("pinned again: the same thread", native.threads[0], native.threads[1])

        runtime.load("/m/a.gguf", emptyList(), 0, { plenty }, settings = off)
        runtime.generate("{}", 8) { true }
        assertTrue("a pinned pool ran on the old thread: a new one", native.threads[2] !== native.threads[1])
        assertTrue(native.threads[2].name == "llama-generate")

        runtime.load("/m/a.gguf", emptyList(), 0, { plenty }, settings = off)
        runtime.generate("{}", 8) { true }
        assertEquals("never pinned since: kept", native.threads[2], native.threads[3])
        runtime.unload()
    }

    @Test
    fun `the loaded model is announced at every load and unload`() = runBlocking {
        val runtime = LlamaCppRuntime(SwitchNative(FakeModel()), fastCores = emptyList())
        assertNull(runtime.loadedModel.value)
        val plan = runtime.load("/m/a.gguf", emptyList(), 0, { plenty }, settings = LlamaCppLoadSettings(checkpoints = false))
        assertEquals(LoadedModel("/m/a.gguf", LlamaCppLoadSettings(checkpoints = false), plan.residentBytes), runtime.loadedModel.value)
        runtime.unload()
        assertNull(runtime.loadedModel.value)
    }

    @Test
    fun `the loaded file and its switches are known until it is unloaded`() = runBlocking {
        val runtime = LlamaCppRuntime(SwitchNative(FakeModel()), fastCores = emptyList())
        val settings = LlamaCppLoadSettings(pinToFastCores = false, checkpoints = false)
        runtime.load("/m/a.gguf", emptyList(), 0, { plenty }, settings = settings)
        assertEquals("/m/a.gguf", runtime.loadedModelPath)
        assertEquals(settings, runtime.loadedSettings)
        runtime.unload()
        assertNull(runtime.loadedModelPath)
        assertNull(runtime.loadedSettings)
    }

    @Test
    fun `speeds with the threads left to Android are kept apart only where fast cores are known`() {
        assertEquals("CPU", LlamaCppRuntime.speedAccelerator(pinToFastCores = true, fastCores = listOf(4, 5, 6, 7)))
        assertEquals("CPU-unpinned", LlamaCppRuntime.speedAccelerator(pinToFastCores = false, fastCores = listOf(4, 5, 6, 7)))
        assertEquals("no core is singled out either way", "CPU", LlamaCppRuntime.speedAccelerator(pinToFastCores = false, fastCores = emptyList()))
        val runtime = LlamaCppRuntime(NoopNative(), fastCores = emptyList())
        assertFalse("no fast core known: never on them", runtime.onFastCores(LlamaCppLoadSettings()))
    }

    @Test
    fun `a model loaded with other switches loads again at its next turn, and the same ones only replan`() = runBlocking {
        val native = SwitchNative(windowModel())
        val runtime = LlamaCppRuntime(native, fastCores = listOf(4, 5, 6, 7))
        val loadedPath = AtomicReference<String?>(null)

        LlamaCppProvider.ensureLoaded(runtime, loadedPath, "/m/spark.gguf", emptyList(), 0, { plenty })
        LlamaCppProvider.ensureLoaded(runtime, loadedPath, "/m/spark.gguf", emptyList(), 0, { plenty })
        assertEquals("the same switches keep the model", 1, native.loads)

        val off = LlamaCppLoadSettings(pinToFastCores = false, checkpoints = false)
        LlamaCppProvider.ensureLoaded(runtime, loadedPath, "/m/spark.gguf", emptyList(), 0, { plenty }, settings = off)
        assertEquals("a changed switch loads it again", 2, native.loads)
        assertEquals(false, native.contextCheckpoints)
        assertEquals(emptyList<Int>(), native.poolCores)
        assertEquals(off, runtime.loadedSettings)
        assertEquals("/m/spark.gguf", loadedPath.get())
        runtime.unload()
    }

    @Test
    fun `the context of a model loaded with other switches is the one its next load plans`() = runBlocking {
        val runtime = LlamaCppRuntime(SwitchNative(FakeModel()), fastCores = listOf(4, 5, 6, 7))
        val loadedPath = AtomicReference<String?>(null)
        LlamaCppProvider.ensureLoaded(runtime, loadedPath, "/m/a.gguf", emptyList(), 0, { plenty }, maxContext = 4096)

        assertEquals(4096, LlamaCppProvider.contextTokensFor(runtime, loadedPath, "/m/a.gguf", { plenty }, maxContext = null))
        assertEquals(
            "a load with the new switches has no ceiling here",
            16384,
            LlamaCppProvider.contextTokensFor(runtime, loadedPath, "/m/a.gguf", { plenty }, maxContext = null, LlamaCppLoadSettings(checkpoints = false)),
        )
        runtime.unload()
    }

    @Test
    fun `a card shows the loaded plan for the model loaded with these switches, else the planned one`() = runBlocking {
        val runtime = LlamaCppRuntime(SwitchNative(FakeModel()), fastCores = listOf(4, 5, 6, 7))
        runtime.load("/m/a.gguf", emptyList(), 0, { plenty }, maxContext = 4096)

        var planned = 0
        val loaded = LlamaCppProvider.loadFactsFor(runtime, "/m/a.gguf", LlamaCppLoadSettings()) { planned++; null }
        assertTrue(loaded.loaded)
        assertEquals(4096, loaded.contextTokens)
        assertEquals(runtime.loadedPlan()!!.residentBytes, loaded.residentBytes)
        assertEquals(0, planned)
        assertTrue(loaded.onFastCores)
        assertEquals("CPU", loaded.accelerator)

        val other = LlamaCppProvider.loadFactsFor(runtime, "/m/b.gguf", LlamaCppLoadSettings()) {
            runtime.plannedLoad("/m/b.gguf", plenty)
        }
        assertFalse(other.loaded)
        assertEquals(16384, other.contextTokens)
        assertEquals(LlamaCppRuntime.defaultThreads(), other.threads)

        val unpinned = LlamaCppProvider.loadFactsFor(runtime, "/m/a.gguf", LlamaCppLoadSettings(pinToFastCores = false)) { null }
        assertFalse("other switches: the next load's, not measured here", unpinned.loaded)
        assertNull(unpinned.contextTokens)
        assertNull(unpinned.residentBytes)
        assertFalse(unpinned.onFastCores)
        assertEquals("CPU-unpinned", unpinned.accelerator)
        runtime.unload()
    }

    @Test
    fun `the CPU features are the ones the CPU backend reports on`() {
        assertEquals(
            listOf("NEON", "ARM_FMA", "FP16_VA", "MATMUL_INT8", "DOTPROD", "REPACK"),
            LlamaCppRuntime.cpuFeatures(
                "CPU : NEON = 1 | ARM_FMA = 1 | FP16_VA = 1 | MATMUL_INT8 = 1 | SVE = 0 | DOTPROD = 1 | REPACK = 1 | ",
            ),
        )
        assertEquals(
            "another backend's features are not the CPU's",
            listOf("NEON"),
            LlamaCppRuntime.cpuFeatures("CPU : NEON = 1 | OTHER : FAST = 1 | "),
        )
        assertEquals(emptyList<String>(), LlamaCppRuntime.cpuFeatures(""))
    }
}
