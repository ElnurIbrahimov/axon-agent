package me.rerere.llamacpp

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.atomic.AtomicReference

/**
 * The app sized an on-device request from the context length stored with the model (or assumed
 * 8,192), not from the context the engine really has. The provider now says it: the loaded
 * context, or the one a load would plan now from dry runs of the file's load, the free memory
 * and the model's context ceiling.
 */
class LlamaCppContextTokensTest {

    /** Measures each file as [files] says; a file it does not know does not load. */
    private class FileNative(private val files: Map<String, FakeModel>) : LlamaCppNative by NoopNative() {
        var loads = 0

        override fun loadModel(path: String, onProgress: (Float) -> Unit): Long {
            loads++
            return 1L
        }

        override fun measureMemory(
            path: String, nCtx: Int, nBatch: Int, nUBatch: Int, cacheTypeK: String, cacheTypeV: String, checkpoints: Boolean,
        ) = files[path]?.measure(nCtx, cacheTypeK)
    }

    private val plenty = 12_000_000_000L
    private val vela = "/models/vela.gguf"
    private val sol = "/models/sol.gguf"

    @Test
    fun `a loaded model reports the context it was created with`() = runBlocking {
        val runtime = LlamaCppRuntime(FileNative(mapOf(sol to FakeModel())))
        val loadedPath = AtomicReference<String?>(null)
        LlamaCppProvider.ensureLoaded(runtime, loadedPath, sol, emptyList(), 0, { plenty }, maxContext = 8192)

        val tokens = LlamaCppProvider.contextTokensFor(
            runtime, loadedPath, sol,
            availableRamBytes = { error("a loaded model's context needs no free-memory reading") },
            maxContext = null,
        )

        assertEquals(8192, tokens)
        runtime.unload()
    }

    @Test
    fun `a model not loaded reports the plan a load would make now, under its context cap`() {
        val model = FakeModel()
        val native = FileNative(mapOf(vela to model))
        val runtime = LlamaCppRuntime(native)
        val nothingLoaded = AtomicReference<String?>(null)

        assertEquals(16384, LlamaCppProvider.contextTokensFor(runtime, nothingLoaded, vela, { plenty }, maxContext = null))
        assertEquals(8192, LlamaCppProvider.contextTokensFor(runtime, nothingLoaded, vela, { plenty }, maxContext = 8192))
        assertEquals(
            "less free memory plans what the planner would",
            ContextPlanner.plan(model::measure, 6_000_000_000L, emptyList(), 0)!!.nCtx,
            LlamaCppProvider.contextTokensFor(runtime, nothingLoaded, vela, { 6_000_000_000L }, maxContext = null),
        )
        assertEquals("nothing was loaded to answer", 0, native.loads)
    }

    @Test
    fun `another loaded model does not answer for this one`() = runBlocking {
        val runtime = LlamaCppRuntime(FileNative(mapOf(sol to FakeModel(nCtxTrain = 4096), vela to FakeModel())))
        val loadedPath = AtomicReference<String?>(null)
        LlamaCppProvider.ensureLoaded(runtime, loadedPath, sol, emptyList(), 0, { plenty })
        assertEquals(4096, runtime.loadedContextTokens())

        assertEquals(16384, LlamaCppProvider.contextTokensFor(runtime, loadedPath, vela, { plenty }, maxContext = null))
        runtime.unload()
    }

    @Test
    fun `a file that cannot be read has no answer`() {
        val runtime = LlamaCppRuntime(FileNative(files = emptyMap()))

        assertNull(LlamaCppProvider.contextTokensFor(runtime, AtomicReference(null), vela, { plenty }, maxContext = null))
    }

    @Test
    fun `the plan for a file not loaded is the one its load makes`() = runBlocking {
        val sizes = listOf(4096, 8192, 16384, 32768).map { train ->
            val native = FileNative(mapOf(vela to FakeModel(nCtxTrain = train)))
            val planned = LlamaCppRuntime(native).plannedContextTokens(vela, plenty)
            val runtime = LlamaCppRuntime(native)
            val loaded = runtime.load(vela, emptyList(), 0, { plenty }).nCtx
            runtime.unload()
            planned to loaded
        }
        sizes.forEach { (planned, loaded) -> assertEquals(loaded, planned) }
        assertEquals(listOf(4096, 8192, 16384, 16384), sizes.map { it.second })
    }
}
