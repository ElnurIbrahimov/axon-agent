package me.rerere.llamacpp

import kotlinx.coroutines.runBlocking
import me.rerere.locallm.MemoryGuard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryRefusalTest {

    @Test
    fun `a model that cannot fit is refused before the context is created`() {
        // MemoryGuard.decide is the same gate LiteRT uses; reuse it rather than
        // inventing a second memory policy.
        val decision = MemoryGuard.decide(
            modelFileBytes = 6_000_000_000L,
            availMemBytes = 2_000_000_000L,
        )
        assertTrue("a 6GB model on a 2GB budget must be refused", decision is MemoryGuard.Decision.TooLarge)
    }

    /** Records whether the weights were ever read. */
    private class GuardedNative(model: FakeModel) : LlamaCppNative by NoopNative(model) {
        var loads = 0
        override fun loadModel(path: String, onProgress: (Float) -> Unit): Long { loads++; return 1L }
    }

    @Test
    fun `load throws ModelTooLargeException rather than letting the OS kill us, before reading a weight`() = runBlocking {
        val native = GuardedNative(FakeModel(weightsBytes = 9_000_000_000L))
        val runtime = LlamaCppRuntime(native)
        val error = runCatching {
            runtime.load("/tmp/huge.gguf", emptyList(), 0, availableRamBytes = { 2_000_000_000L })
        }.exceptionOrNull()
        assertTrue("expected ModelTooLargeException, got $error", error is ModelTooLargeException)
        assertEquals("the dry runs refused it: the weights were never read", 0, native.loads)
    }

    @Test
    fun `the guard judges the whole measured load, not the weights alone`() = runBlocking {
        // 3 GB of weights against 4.4 GB free: under 70% of it (3.08 GB), the share a model file
        // alone may take. With the smallest context's cache (a 28-layer, 8-head model: 448 MiB at
        // 4K) and the compute buffers the load is about 3.87 GB, over the 85% (3.74 GB) a measured
        // load may take. Judged by its weights alone, a load like this one went through to an
        // out-of-memory kill.
        val model = borderlineModel()
        assertTrue(MemoryGuard.decide(model.weightsBytes, 4_400_000_000L) == MemoryGuard.Decision.Ok)
        val runtime = LlamaCppRuntime(GuardedNative(model))

        val error = runCatching {
            runtime.load("/tmp/borderline.gguf", emptyList(), 0, availableRamBytes = { 4_400_000_000L })
        }.exceptionOrNull()

        assertTrue("expected ModelTooLargeException, got $error", error is ModelTooLargeException)
        // It names what the load needs: the measured total over the measured load's share.
        val needed = (model.residentAt(4096, KvCacheType.F16) / MemoryGuard.MEASURED_LOAD_FRACTION / 1_000_000).toLong()
        assertTrue("got: ${error?.message}", error?.message?.contains("about ${needed}MB free") == true)
    }

    @Test
    fun `a measured load is not held to the headroom a file size needs`() = runBlocking {
        // The same 3.87 GB load with 4.6 GB free: over 70% of it (3.22 GB), the share that leaves
        // a model file room for its cache and compute buffers. Those are already in the measured
        // figure, so it is held to 85% (3.91 GB), and it loads.
        val model = borderlineModel()
        assertTrue(MemoryGuard.decide(model.residentAt(4096, KvCacheType.F16), 4_600_000_000L) is MemoryGuard.Decision.TooLarge)
        val native = GuardedNative(model)
        val runtime = LlamaCppRuntime(native)

        val plan = runtime.load("/tmp/borderline.gguf", emptyList(), 0, availableRamBytes = { 4_600_000_000L })

        assertEquals(4096, plan.nCtx)
        assertEquals(1, native.loads)
        runtime.unload()
    }

    /** Holds its model from load to free, the way the memory it takes is held. */
    private class HoldingNative(model: FakeModel) : LlamaCppNative by NoopNative(model) {
        @Volatile
        var holding = false
        override fun loadModel(path: String, onProgress: (Float) -> Unit): Long { holding = true; return 1L }
        override fun freeModel(handle: Long) { holding = false }
    }

    @Test
    fun `a switch to another model reads free memory after the first one is released`() = runBlocking {
        // The borderline load needs about 4.55 GB free. While the first model is held only 3 GB
        // reads free; once it is released, 6 GB does.
        val native = HoldingNative(borderlineModel())
        val runtime = LlamaCppRuntime(native)
        val freeNow = { if (native.holding) 3_000_000_000L else 6_000_000_000L }
        runtime.load("/tmp/first.gguf", emptyList(), 0, availableRamBytes = freeNow)

        val second = runCatching { runtime.load("/tmp/second.gguf", emptyList(), 0, availableRamBytes = freeNow) }

        assertTrue("refused with the first model's memory still counted: ${second.exceptionOrNull()}", second.isSuccess)
        runtime.unload()
    }

    /** 3 GB of weights, 112 KiB of f16 cache a token, 400 MB of compute buffers: 3.87 GB at 4K. */
    private fun borderlineModel() = FakeModel(
        weightsBytes = 3_000_000_000L,
        f16CacheBytesPerToken = 28L * 8 * 128 * 2 * 2,
        computeBytes = 400_000_000L,
        nCtxTrain = 4096,
    )

    @Test
    fun `a load the measured figure fits goes ahead at the size the planner picked`() = runBlocking {
        val model = FakeModel(nCtxTrain = 8192)
        val native = GuardedNative(model)
        val runtime = LlamaCppRuntime(native)

        val plan = runtime.load("/tmp/fits.gguf", emptyList(), 0, availableRamBytes = { 6_000_000_000L })

        assertEquals(8192, plan.nCtx)
        assertEquals(model.residentAt(8192, KvCacheType.F16), plan.residentBytes)
        assertEquals(1, native.loads)
        runtime.unload()
    }
}
