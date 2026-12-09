package me.rerere.llamacpp

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The provider starts a generation on a worker thread and Stop calls cancel. A Stop that landed
 * before the worker reached native code was lost (the native side cleared its cancel flag as each
 * generation began), so the generation ran to its end holding the model lock, and the next message
 * was refused as "this model is busy".
 */
class LlamaCppCancelRaceTest {

    private class RecordingNative : LlamaCppNative by NoopNative() {
        val calls = mutableListOf<String>()
        override fun modelInfo(handle: Long): String = """
            {"n_layers":26,"n_embd":2048,"n_head_kv":4,"n_embd_head_k":256,
             "n_embd_head_v":256,"n_vocab":262144,"n_ctx_train":32768,
             "sliding_window":0,"weights_bytes":2600000000}
        """.trimIndent()
        override fun cancelGeneration(handle: Long) { calls += "cancel" }
        override fun resetCancel(handle: Long) { calls += "reset" }
        override fun generate(
            ctxHandle: Long,
            modelHandle: Long,
            appliedTemplateJson: String,
            maxTokens: Int,
            onProgress: (done: Int, total: Int) -> Unit,
            onStats: (GenerationStats) -> Unit,
            onPiece: (String) -> Boolean,
        ): GenerationStop {
            calls += "generate"
            return GenerationStop.END
        }
    }

    private fun loaded(native: RecordingNative) = LlamaCppRuntime(native).also {
        runBlocking { it.load("/tmp/m.gguf", emptyList(), 0, 12_000_000_000L) }
    }

    @Test
    fun `a stop that lands before the generation starts is not lost`() {
        val native = RecordingNative()
        val runtime = loaded(native)
        val generation = runtime.newGeneration()

        runtime.cancelGeneration(generation)
        val stop = runtime.generate("{}", 8, generation = generation) { true }

        assertEquals("the cancelled generation never reaches native code", false, "generate" in native.calls)
        assertEquals("and reports a stop", GenerationStop.STOPPED, stop)
    }

    @Test
    fun `a stop for an earlier generation does not cancel the next one`() {
        val native = RecordingNative()
        val runtime = loaded(native)
        runtime.cancelGeneration(runtime.newGeneration())
        native.calls.clear()

        runtime.generate("{}", 8, generation = runtime.newGeneration()) { true }

        assertEquals(listOf("reset", "generate"), native.calls)
    }
}
