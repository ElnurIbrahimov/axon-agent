package me.rerere.llamacpp

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * A local model can go minutes without a chunk while it loads or reads a long prompt, and the
 * generation loop's stall watchdog ended such a turn as dead. A chat stream now sends one
 * heartbeat per tick in which the native side made real progress, and nothing while it is
 * silent, so a hung model still meets the watchdog. Virtual time: a 15-second tick costs nothing.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LlamaCppHeartbeatTest {

    private val tick = LlamaCppProvider.HEARTBEAT_TICK_MS

    private fun heartbeats(chunks: List<StreamChunk>) = chunks.count { it == StreamChunk.Heartbeat }

    @Test
    fun `one heartbeat per tick with activity and none while silent`() = runTest {
        val chunks = mutableListOf<StreamChunk>()
        val collector = launch {
            LlamaCppProvider.withHeartbeats { onActivity ->
                delay(tick / 3)
                // Two signs of life in one tick still make one heartbeat.
                onActivity()
                onActivity()
                delay(4 * tick)
                onActivity()
                delay(2 * tick)
            }.collect { chunks += it }
        }

        advanceTimeBy(tick + 1)
        runCurrent()
        assertEquals("activity in the first tick", 1, heartbeats(chunks))

        advanceTimeBy(3 * tick)
        runCurrent()
        assertEquals("silent ticks send nothing", 1, heartbeats(chunks))

        advanceTimeBy(2 * tick)
        runCurrent()
        assertEquals("activity again, one more", 2, heartbeats(chunks))

        advanceTimeBy(2 * tick)
        runCurrent()
        assertTrue("the stream ends when its block does", collector.isCompleted)
        assertEquals(2, heartbeats(chunks))
    }

    /** A native side the test drives one step at a time from its own thread. */
    private class SteppedNative : LlamaCppNative by NoopNative() {
        private val steps = LinkedBlockingQueue<String>()
        private val taken = LinkedBlockingQueue<String>()

        /** Runs [name] on the generation thread and waits until it has happened. */
        fun step(name: String) {
            steps.put(name)
            assertEquals(name, taken.poll(10, TimeUnit.SECONDS))
        }

        /** Lets the generation end; nothing to wait for. */
        fun end() = steps.put("end")

        override fun modelInfo(handle: Long): String = """
            {"n_layers":26,"n_embd":2048,"n_head_kv":4,"n_embd_head_k":256,
             "n_embd_head_v":256,"n_vocab":262144,"n_ctx_train":32768,
             "sliding_window":0,"weights_bytes":2600000000}
        """.trimIndent()

        override fun generate(
            ctxHandle: Long,
            modelHandle: Long,
            appliedTemplateJson: String,
            maxTokens: Int,
            onProgress: (done: Int, total: Int) -> Unit,
            onStats: (GenerationStats) -> Unit,
            onPiece: (String) -> Boolean,
        ): GenerationStop {
            while (true) {
                val step = steps.poll(10, TimeUnit.SECONDS) ?: return GenerationStop.END
                when (step) {
                    "slice" -> onProgress(512, 2048)
                    "token" -> onPiece("<tool_call>{\"name\": \"get_weather\", \"arguments\": {\"city\": \"Par")
                    else -> return GenerationStop.END
                }
                taken.put(step)
            }
        }

        // A tool call whose arguments never complete: the tracker holds all of it back, so its
        // tokens reach no chunk until the final parse flushes it.
        override fun parseChat(text: String, isPartial: Boolean, appliedTemplateJson: String): String =
            """{"role":"assistant","content":"","reasoning_content":"","tool_calls":[""" +
                """{"id":"call_1","type":"function","function":{"name":"get_weather","arguments":"{\"city\": \"Par"}}]}"""
    }

    @Test
    fun `a chat beats on prompt slices and on held-back tool call tokens, not while native is silent`() = runTest {
        val native = SteppedNative()
        val runtime = LlamaCppRuntime(native)
        runtime.load("/tmp/m.gguf", emptyList(), 0, 12_000_000_000L)
        val chunks = mutableListOf<StreamChunk>()
        val collector = launch {
            LlamaCppProvider.withHeartbeats { onActivity ->
                LlamaCppProvider.streamFromLoadedModel(
                    runtime = runtime,
                    messages = listOf(UIMessage.user("Is it raining in Paris, Lea?")),
                    params = TextGenerationParams(model = Model(modelId = "test.gguf"), maxTokens = 64),
                    onActivity = onActivity,
                    chat = true,
                ).collect { send(it) }
            }.collect { chunks += it }
        }
        // The ticker now waits for its first tick, and the generation for its first step.
        runCurrent()

        advanceTimeBy(3 * tick)
        runCurrent()
        assertEquals("a native side that reports nothing gets no heartbeat", 0, heartbeats(chunks))

        native.step("slice")
        advanceTimeBy(tick)
        runCurrent()
        assertEquals("a prompt slice is a sign of life", 1, heartbeats(chunks))

        native.step("token")
        advanceTimeBy(tick)
        runCurrent()
        assertEquals("so is a token", 2, heartbeats(chunks))
        assertTrue("the held-back tool call sent nothing else", chunks.all { it == StreamChunk.Heartbeat })

        advanceTimeBy(4 * tick)
        runCurrent()
        assertEquals("silent again, nothing more", 2, heartbeats(chunks))

        native.end()
        collector.join()
        assertTrue("the stream still finishes, got ${chunks.last()}", chunks.last() is StreamChunk.Finish)
        runtime.unload()
    }
}
