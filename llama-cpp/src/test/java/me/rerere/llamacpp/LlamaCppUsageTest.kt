package me.rerere.llamacpp

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * An on-device reply reported no usage, so the context meter stayed empty for local chats and
 * token limits counted nothing. Every reply now ends with what it cost, from native code's own
 * counts: the whole prompt (the part reused from the warm cache included), that reused part, and
 * the tokens written.
 */
class LlamaCppUsageTest {

    /** Takes [busyMs], writes [pieces], then reports [stats] (none: a Stop kept it from starting). */
    private class CostingNative(
        private val stats: GenerationStats?,
        private val stop: GenerationStop = GenerationStop.END,
        private val pieces: List<String> = listOf("ok"),
        private val parsed: (String) -> String = { text ->
            """{"role":"assistant","content":"$text","reasoning_content":"","tool_calls":[]}"""
        },
        private val busyMs: Long = 0,
    ) : LlamaCppNative by NoopNative(nCtxTrain = 8192) {
        override fun generate(
            ctxHandle: Long, modelHandle: Long, appliedTemplateJson: String, maxTokens: Int,
            onProgress: (done: Int, total: Int) -> Unit, onStats: (GenerationStats) -> Unit,
            onPiece: (String) -> Boolean,
        ): GenerationStop {
            if (busyMs > 0) Thread.sleep(busyMs)
            pieces.forEach { onPiece(it) }
            stats?.let(onStats)
            return stop
        }

        override fun parseChat(text: String, isPartial: Boolean, parser: String): String = parsed(text)
    }

    private val params = TextGenerationParams(model = Model(modelId = "test.gguf"), maxTokens = 64)

    private suspend fun chunksFrom(native: CostingNative, onCost: (GenerationCost) -> Unit = {}): List<StreamChunk> {
        val runtime = LlamaCppRuntime(native)
        runtime.load("/tmp/m.gguf", emptyList(), 0, { 12_000_000_000L }, threads = 4)
        val chunks = LlamaCppProvider.streamFromLoadedModel(
            runtime, listOf(UIMessage.user("Hi, it is Noor again")), params, onCost = onCost,
        ).toList()
        runtime.unload()
        return chunks
    }

    @Test
    fun `a warm turn reports the whole prompt, the reused part as cached, and the reply, right before its Finish`() = runBlocking {
        val stats = GenerationStats(promptTokens = 900, reusedTokens = 640, promptMs = 1_200, decodedTokens = 42, decodeMs = 3_000)

        val chunks = chunksFrom(CostingNative(stats))

        assertEquals(StreamChunk.Finish(), chunks.last())
        assertEquals(
            StreamChunk.Usage(TokenUsage(promptTokens = 900, completionTokens = 42, cachedTokens = 640, totalTokens = 942)),
            chunks[chunks.size - 2],
        )
    }

    @Test
    fun `a cold turn reports nothing cached`() = runBlocking {
        val stats = GenerationStats(promptTokens = 2_400, reusedTokens = 0, promptMs = 30_000, decodedTokens = 7, decodeMs = 900)

        val usage = chunksFrom(CostingNative(stats)).filterIsInstance<StreamChunk.Usage>().single().usage

        assertEquals(TokenUsage(promptTokens = 2_400, completionTokens = 7, cachedTokens = 0, totalTokens = 2_407), usage)
    }

    @Test
    fun `a reply the cap cut short reports its usage too`() = runBlocking {
        val stats = GenerationStats(promptTokens = 300, reusedTokens = 100, promptMs = 400, decodedTokens = 64, decodeMs = 2_000)

        val chunks = chunksFrom(CostingNative(stats, stop = GenerationStop.LENGTH))

        assertEquals(StreamChunk.Finish(finishReason = "length"), chunks.last())
        assertEquals(364, (chunks[chunks.size - 2] as StreamChunk.Usage).usage.totalTokens)
    }

    @Test
    fun `a reply that calls a tool reports its usage too`() = runBlocking {
        val stats = GenerationStats(promptTokens = 500, reusedTokens = 480, promptMs = 90, decodedTokens = 18, decodeMs = 700)
        val toolCall = """{"role":"assistant","content":"","reasoning_content":"","tool_calls":[""" +
            """{"id":"call_7","type":"function","function":{"name":"get_weather","arguments":"{\"city\":\"Lagos\"}"}}]}"""

        val chunks = chunksFrom(CostingNative(stats, parsed = { toolCall }))

        assertTrue("the call went out", chunks.any { it is StreamChunk.ToolCallStart })
        assertEquals(StreamChunk.Finish(), chunks.last())
        assertEquals(
            TokenUsage(promptTokens = 500, completionTokens = 18, cachedTokens = 480, totalTokens = 518),
            (chunks[chunks.size - 2] as StreamChunk.Usage).usage,
        )
    }

    @Test
    fun `a generation a Stop kept from starting reports no usage`() = runBlocking {
        val chunks = chunksFrom(CostingNative(stats = null, stop = GenerationStop.STOPPED, pieces = emptyList()))

        assertTrue(chunks.none { it is StreamChunk.Usage })
    }

    @Test
    fun `generateText's result carries the same usage`() = runBlocking {
        val stats = GenerationStats(promptTokens = 900, reusedTokens = 640, promptMs = 1_200, decodedTokens = 42, decodeMs = 3_000)
        val runtime = LlamaCppRuntime(CostingNative(stats))
        runtime.load("/tmp/m.gguf", emptyList(), 0, { 12_000_000_000L })

        val result = LlamaCppProvider.generateFromLoadedModel(runtime, listOf(UIMessage.user("a title for Noor's chat")), params)

        assertEquals(TokenUsage(promptTokens = 900, completionTokens = 42, cachedTokens = 640, totalTokens = 942), result.usage)
        runtime.unload()
    }

    @Test
    fun `the cost goes on for the speed samples with the threads it ran on`() = runBlocking {
        val stats = GenerationStats(promptTokens = 900, reusedTokens = 640, promptMs = 1_200, decodedTokens = 42, decodeMs = 3_000)
        var cost: GenerationCost? = null

        chunksFrom(CostingNative(stats), onCost = { cost = it })

        assertEquals(stats, cost?.stats)
        assertEquals(4, cost?.threads)
        // The fake reads and writes in no time, so the time outside them cannot be negative.
        assertEquals(0L, cost?.fixedCostMs)
    }

    @Test
    fun `the time a saved start took is not a turn's fixed cost`() = runBlocking {
        // 400 ms went on loading a saved start: no reading, no writing, and no fixed cost either.
        val loading = GenerationStats(promptTokens = 900, reusedTokens = 600, promptMs = 0, decodedTokens = 1, decodeMs = 0, startMs = 400)
        var cost: GenerationCost? = null
        chunksFrom(CostingNative(loading, busyMs = 400), onCost = { cost = it })
        assertTrue("left out: ${cost?.fixedCostMs}", cost!!.fixedCostMs < 300)

        // The same 400 ms not said to be a start's counts as the turn's own.
        chunksFrom(CostingNative(loading.copy(startMs = 0), busyMs = 400), onCost = { cost = it })
        assertTrue("counted: ${cost?.fixedCostMs}", cost!!.fixedCostMs >= 400)
    }

    @Test
    fun `no cost goes on when nothing ran`() = runBlocking {
        var cost: GenerationCost? = null

        chunksFrom(CostingNative(stats = null, stop = GenerationStop.STOPPED, pieces = emptyList()), onCost = { cost = it })

        assertNull(cost)
    }
}
