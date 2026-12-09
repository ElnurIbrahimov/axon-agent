package me.rerere.locallm.litert

import me.rerere.ai.core.TokenUsage
import me.rerere.locallm.ArmedWork
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.util.concurrent.CancellationException

/**
 * A LiteRT reply reported no usage. Each turn now ends with what it cost: the engine counts the
 * tokens its conversation holds (prefill plus decode) but not how they split, so the reply's
 * share is estimated from its text; without the engine's counts it is all estimated, at four
 * characters a token.
 */
class LiteRtUsageTest {

    @Test
    fun `a warm turn takes its counts from the engine and estimates only the reply's share`() {
        val usage = LiteRtProvider.turnUsage(
            promptChars = 40_000,
            newChars = 400,
            replyChars = 200,
            tokensBefore = 9_000,
            tokensAfter = 9_260,
        )

        assertEquals(TokenUsage(promptTokens = 9_210, completionTokens = 50, cachedTokens = 9_000, totalTokens = 9_260), usage)
    }

    @Test
    fun `a rebuilt conversation caches nothing`() {
        val usage = LiteRtProvider.turnUsage(
            promptChars = 12_000,
            newChars = 12_000,
            replyChars = 400,
            tokensBefore = 0,
            tokensAfter = 3_100,
        )

        assertEquals(TokenUsage(promptTokens = 3_000, completionTokens = 100, cachedTokens = 0, totalTokens = 3_100), usage)
    }

    @Test
    fun `the reply's share never exceeds what the turn added`() {
        val usage = LiteRtProvider.turnUsage(
            promptChars = 4_000,
            newChars = 40,
            replyChars = 400,
            tokensBefore = 1_000,
            tokensAfter = 1_010,
        )

        assertEquals(TokenUsage(promptTokens = 1_000, completionTokens = 10, cachedTokens = 1_000, totalTokens = 1_010), usage)
    }

    @Test
    fun `without the engine's counts it is all estimated from the text`() {
        val warm = LiteRtProvider.turnUsage(promptChars = 4_000, newChars = 400, replyChars = 200, tokensBefore = null, tokensAfter = null)
        assertEquals(TokenUsage(promptTokens = 1_000, completionTokens = 50, cachedTokens = 900, totalTokens = 1_050), warm)

        val cold = LiteRtProvider.turnUsage(promptChars = 4_000, newChars = 4_000, replyChars = 0, tokensBefore = 0, tokensAfter = null)
        assertEquals(TokenUsage(promptTokens = 1_000, completionTokens = 0, cachedTokens = 0, totalTokens = 1_000), cold)
    }
}

/**
 * The engine's token count is read after the reply has streamed and only feeds the usage. An
 * error there, an SDK Error included, used to fail a turn the user had already seen answered.
 */
class LiteRtTokenCountTest {

    @Test
    fun `an engine that cannot count leaves the usage to the estimate, whatever it throws`() {
        assertEquals(9_260, LiteRtRuntime.countOrNull { 9_260 })
        assertNull(LiteRtRuntime.countOrNull { throw IllegalStateException("Conversation is not alive") })
        assertNull(LiteRtRuntime.countOrNull { throw UnsatisfiedLinkError("nativeConversationGetTokenCount") })
    }

    @Test
    fun `a cancellation still cancels`() {
        assertThrows(CancellationException::class.java) {
            LiteRtRuntime.countOrNull { throw CancellationException("Stop") }
        }
    }
}

/**
 * The app sized a LiteRT request from the context stored with the model. The provider now says
 * what the engine really gets: the user's override, else the model's default, never past what
 * the file can hold.
 */
class LiteRtContextTokensTest {

    @Test
    fun `without an override a model gets its curated default`() {
        assertEquals(16384, LiteRtProvider.engineContextFor("gemma-4-E2B-it.litertlm", declaredCeiling = null, maxTokensOverride = null))
    }

    @Test
    fun `an override is honoured up to the model's ceiling`() {
        assertEquals(32768, LiteRtProvider.engineContextFor("gemma-4-E2B-it.litertlm", declaredCeiling = null, maxTokensOverride = 32768))
        assertEquals(32768, LiteRtProvider.engineContextFor("gemma-4-E2B-it.litertlm", declaredCeiling = null, maxTokensOverride = 65536))
    }

    @Test
    fun `what the file declares is the ceiling first`() {
        assertEquals(8192, LiteRtProvider.engineContextFor("gemma-4-E2B-it.litertlm", declaredCeiling = 8192, maxTokensOverride = null))
    }

    @Test
    fun `a pasted model is held to the size in its name`() {
        val pasted = "Pasted-0.5B_q8_ekv2048.litertlm"
        assertEquals(2048, LiteRtProvider.engineContextFor(pasted, declaredCeiling = null, maxTokensOverride = null))
        assertEquals(2048, LiteRtProvider.engineContextFor(pasted, declaredCeiling = null, maxTokensOverride = 8000))
    }
}

/**
 * The silent-work cap reads the speed learnt on the processor the next load will ask for, as the
 * load itself decides it.
 */
class LiteRtNextAcceleratorTest {

    private class MapStore : CrashMarkerStore {
        val map = linkedMapOf<String, Any?>()
        override fun all(): Map<String, *> = map.toMap()
        override fun put(key: String, value: String) {
            map[key] = value
        }
        override fun remove(keys: Collection<String>) {
            keys.forEach { map.remove(it) }
        }
    }

    private fun key(model: String) = { accelerator: String -> "0.13.1|$accelerator|$model" }

    @Test
    fun `the GPU unless the CPU is forced or the GPU already failed to start in this process`() {
        val gpu = GpuFallbackState(store = MapStore(), pid = { 100 })
        assertEquals("GPU", gpu.acceleratorFor(forceCpu = false, keyFor = key("gemma.litertlm")))
        assertEquals("CPU", gpu.acceleratorFor(forceCpu = true, keyFor = key("gemma.litertlm")))

        gpu.recordFallback("CPU")
        assertEquals("CPU", gpu.acceleratorFor(forceCpu = false, keyFor = key("gemma.litertlm")))
    }

    @Test
    fun `an earlier process that died in GPU work on the model sends that model to the CPU`() {
        val store = MapStore()
        store.map["0.13.1|GPU|gemma.litertlm"] = ArmedWork(1, 42).encode()
        val gpu = GpuFallbackState(store = store, pid = { 100 })

        assertEquals("CPU", gpu.acceleratorFor(forceCpu = false, keyFor = key("gemma.litertlm")))
        assertEquals("another model is not held back", "GPU", gpu.acceleratorFor(forceCpu = false, keyFor = key("qwen.litertlm")))
    }
}
