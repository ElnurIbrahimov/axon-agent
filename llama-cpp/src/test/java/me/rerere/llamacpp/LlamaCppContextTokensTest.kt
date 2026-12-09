package me.rerere.llamacpp

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.atomic.AtomicReference

/**
 * The app sized an on-device request from the context length stored with the model (or assumed
 * 8,192), not from the context the engine really has. The provider now says it: the loaded
 * context, or the one a load would plan now from the file, the free memory and the model's
 * context ceiling.
 */
class LlamaCppContextTokensTest {

    /** Loads every model as [loadedTrainContext]; files on disk are read through [files]. */
    private class FileNative(
        private val files: Map<String, String>,
        private val loadedTrainContext: Int = 32768,
    ) : LlamaCppNative by NoopNative() {
        var loads = 0

        override fun loadModel(path: String, onProgress: (Float) -> Unit): Long {
            loads++
            return 1L
        }

        override fun modelInfo(handle: Long): String = PromptFitTest.modelInfoJson(loadedTrainContext)
        override fun readModelInfo(path: String): String? = files[path]
    }

    private val plenty = 12_000_000_000L
    private val vela = "/models/vela.gguf"
    private val sol = "/models/sol.gguf"
    private val velaInfo = PromptFitTest.modelInfoJson(nCtxTrain = 32768)

    @Test
    fun `a loaded model reports the context it was created with`() = runBlocking {
        val runtime = LlamaCppRuntime(FileNative(files = emptyMap()))
        val loadedPath = AtomicReference<String?>(null)
        LlamaCppProvider.ensureLoaded(runtime, loadedPath, sol, emptyList(), 0, plenty, maxContext = 8192)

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
        val native = FileNative(files = mapOf(vela to velaInfo))
        val runtime = LlamaCppRuntime(native)
        val nothingLoaded = AtomicReference<String?>(null)

        assertEquals(32768, LlamaCppProvider.contextTokensFor(runtime, nothingLoaded, vela, { plenty }, maxContext = null))
        assertEquals(16384, LlamaCppProvider.contextTokensFor(runtime, nothingLoaded, vela, { plenty }, maxContext = 16384))
        val info = GgufModelInfo(
            nLayers = 26, nEmbd = 2048, nHeadKv = 4, nEmbdHeadK = 256, nEmbdHeadV = 256,
            nVocab = 262144, nCtxTrain = 32768, slidingWindow = null, weightsBytes = 2_600_000_000L,
        )
        assertEquals(
            "less free memory plans what the planner would",
            ContextPlanner.plan(info, 6_000_000_000L, emptyList(), 0).nCtx,
            LlamaCppProvider.contextTokensFor(runtime, nothingLoaded, vela, { 6_000_000_000L }, maxContext = null),
        )
        assertEquals("nothing was loaded to answer", 0, native.loads)
    }

    @Test
    fun `another loaded model does not answer for this one`() = runBlocking {
        val runtime = LlamaCppRuntime(FileNative(files = mapOf(vela to velaInfo), loadedTrainContext = 4096))
        val loadedPath = AtomicReference<String?>(null)
        LlamaCppProvider.ensureLoaded(runtime, loadedPath, sol, emptyList(), 0, plenty)
        assertEquals(4096, runtime.loadedContextTokens())

        assertEquals(32768, LlamaCppProvider.contextTokensFor(runtime, loadedPath, vela, { plenty }, maxContext = null))
        runtime.unload()
    }

    @Test
    fun `a file that cannot be read has no answer`() {
        val runtime = LlamaCppRuntime(FileNative(files = emptyMap()))

        assertNull(LlamaCppProvider.contextTokensFor(runtime, AtomicReference(null), vela, { plenty }, maxContext = null))
    }

    @Test
    fun `the plan read from a file sizes the context as the same metadata loaded would`() = runBlocking {
        // The same metadata through both doors: read from the file, and reported by a load.
        val sizes = listOf(4096, 8192, 32768).map { train ->
            val info = PromptFitTest.modelInfoJson(train)
            val planned = LlamaCppRuntime(FileNative(files = mapOf(vela to info))).plannedContextTokens(vela, plenty)
            val runtime = LlamaCppRuntime(FileNative(files = emptyMap(), loadedTrainContext = train))
            val loaded = runtime.load(vela, emptyList(), 0, plenty).nCtx
            runtime.unload()
            planned to loaded
        }
        sizes.forEach { (planned, loaded) -> assertEquals(loaded, planned) }
        assertEquals(listOf(4096, 8192, 32768), sizes.map { it.second })
    }
}
