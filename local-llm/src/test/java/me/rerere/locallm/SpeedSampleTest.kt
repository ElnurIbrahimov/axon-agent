package me.rerere.locallm

import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.mutablePreferencesOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * How fast a model reads a prompt depends on the processor it runs on, and a turn that read a
 * few dozen tokens says nothing about it: fixed costs swamp the time. The speeds are learnt per
 * model, processor and thread count, only from turns that read at least 256 new tokens, as an
 * average that follows the phone.
 */
class SpeedSampleTest {

    private val runtime = LocalRuntime.LlamaCpp
    private val model = "Qwen3-4B-Q4_K_M.gguf"

    private fun record(
        prefs: MutablePreferences,
        newTokens: Int,
        promptMs: Long,
        accelerator: String = "CPU",
        threads: Int = 6,
        modelId: String = model,
        decodedTokens: Int = 64,
        decodeMs: Long = 4_000,
        fixedCostMs: Long = 1_000,
    ) = LocalRuntimePreferences.recordSpeedIn(
        prefs, runtime, LocalRuntimePreferences.speedKey(modelId, accelerator, threads),
        newTokens, promptMs, decodedTokens, decodeMs, fixedCostMs,
    )

    private fun read(prefs: MutablePreferences, accelerator: String = "CPU", threads: Int = 6, modelId: String = model) =
        LocalRuntimePreferences.readSpeedSample(prefs, runtime, LocalRuntimePreferences.speedKey(modelId, accelerator, threads))

    @Test
    fun `a turn that read fewer than 256 new tokens teaches nothing`() {
        val prefs = mutablePreferencesOf()

        assertNull(record(prefs, newTokens = 255, promptMs = 1_000))
        assertNull("nothing was written", prefs[LocalRuntimePreferences.Keys.speedSamples(runtime)])
        assertNull(read(prefs))

        assertNotNull(record(prefs, newTokens = 256, promptMs = 1_000))
        assertEquals(256.0, read(prefs)!!.prefillTokensPerSecond, 1e-9)
    }

    @Test
    fun `a turn with no prompt time teaches nothing`() {
        assertNull(LocalRuntimePreferences.foldSpeed(null, newTokens = 4_000, promptMs = 0, decodedTokens = 10, decodeMs = 100, fixedCostMs = 0))
    }

    @Test
    fun `each processor, thread count and model keeps its own sample`() {
        val prefs = mutablePreferencesOf()
        record(prefs, newTokens = 2_000, promptMs = 1_000, accelerator = "GPU", threads = 0)
        record(prefs, newTokens = 2_000, promptMs = 20_000, accelerator = "CPU", threads = 0)
        record(prefs, newTokens = 2_000, promptMs = 10_000, accelerator = "CPU", threads = 4)

        assertEquals(2_000.0, read(prefs, "GPU", threads = 0)!!.prefillTokensPerSecond, 1e-9)
        assertEquals(100.0, read(prefs, "CPU", threads = 0)!!.prefillTokensPerSecond, 1e-9)
        assertEquals(200.0, read(prefs, "CPU", threads = 4)!!.prefillTokensPerSecond, 1e-9)
        assertNull(read(prefs, "CPU", threads = 6))
        assertNull(read(prefs, "GPU", threads = 0, modelId = "gemma-4-E2B-it.litertlm"))
    }

    @Test
    fun `the first turns are averaged and later ones weighted, so the figure follows the phone`() {
        val prefs = mutablePreferencesOf()
        // 1,000, 2,000, 3,000 and 4,000 tokens a second.
        listOf(1_200L, 600L, 400L, 300L).forEach { ms -> record(prefs, newTokens = 1_200, promptMs = ms) }

        val sample = read(prefs)!!
        // The plain average of the first three is 2,000; the fourth then counts 30%.
        assertEquals(2_000.0 + (4_000.0 - 2_000.0) * 0.3, sample.prefillTokensPerSecond, 1e-6)
        assertEquals("four turns of two 512-token units each", 8, sample.samples)
    }

    @Test
    fun `a long chat prompt outweighs the short speed test, and a later test barely moves what chats taught`() {
        val prefs = mutablePreferencesOf()
        // The speed test reads about 512 tokens, fast; a real cold turn reads 4,096, slower.
        record(prefs, newTokens = 512, promptMs = 5_120)
        assertEquals(100.0, read(prefs)!!.prefillTokensPerSecond, 1e-9)
        record(prefs, newTokens = 4_096, promptMs = 81_920)
        val afterChat = read(prefs)!!.prefillTokensPerSecond
        assertTrue("the chat's 50 tokens/s decide, got $afterChat", afterChat < 56.0)

        record(prefs, newTokens = 4_096, promptMs = 81_920)
        record(prefs, newTokens = 4_096, promptMs = 81_920)
        val taught = read(prefs)!!.prefillTokensPerSecond
        record(prefs, newTokens = 512, promptMs = 5_120)
        val afterTest = read(prefs)!!.prefillTokensPerSecond
        assertTrue("a test after the chats moves it by at most 15% of the gap: $taught -> $afterTest", afterTest - taught <= (100.0 - taught) * 0.15 + 1e-9)
    }

    @Test
    fun `the reply speed and the fixed cost are averaged too, and a reply too short to time leaves the speed`() {
        val prefs = mutablePreferencesOf()
        record(prefs, newTokens = 800, promptMs = 1_000, decodedTokens = 3, decodeMs = 100, fixedCostMs = 1_000)
        assertEquals("not measured yet", 0.0, read(prefs)!!.decodeTokensPerSecond, 1e-9)

        record(prefs, newTokens = 800, promptMs = 1_000, decodedTokens = 80, decodeMs = 4_000, fixedCostMs = 2_000)
        assertEquals("the first measured reply speed is taken as it is", 20.0, read(prefs)!!.decodeTokensPerSecond, 1e-9)
        assertEquals(1_500L, read(prefs)!!.fixedCostMs)

        record(prefs, newTokens = 800, promptMs = 1_000, decodedTokens = 2, decodeMs = 10, fixedCostMs = 1_500)
        assertEquals(20.0, read(prefs)!!.decodeTokensPerSecond, 1e-9)
        assertEquals(3, read(prefs)!!.samples)
    }

    @Test
    fun `a new runtime version forgets the samples measured on the old engine`() {
        val liteRt = LocalRuntime.LiteRT
        val keys = LocalRuntimePreferences.Keys
        val prefs = mutablePreferencesOf(keys.sdkVersion(liteRt) to "0.13.1", keys.gpuRetryV1(liteRt) to true)
        LocalRuntimePreferences.recordSpeedIn(prefs, liteRt, LocalRuntimePreferences.speedKey("gemma.litertlm", "GPU", 0), 2_000, 1_000, 64, 4_000, 500)

        LocalRuntimePreferences.applyStartupResets(prefs, liteRt, currentSdkVersion = "0.13.1")
        assertNotNull("the same version keeps them", prefs[keys.speedSamples(liteRt)])

        LocalRuntimePreferences.applyStartupResets(prefs, liteRt, currentSdkVersion = "0.20.1")
        assertNull(prefs[keys.speedSamples(liteRt)])
    }

    @Test
    fun `speeds learnt on another llama cpp build are dropped, and the build is recorded`() {
        val prefs = mutablePreferencesOf()
        record(prefs, newTokens = 1_000, promptMs = 1_000)

        assertTrue("the first build recorded drops what came before it", LocalRuntimePreferences.applyEngineBuild(prefs, runtime, "81bc6b83"))
        assertNull(read(prefs))
        record(prefs, newTokens = 1_000, promptMs = 1_000)

        assertFalse("the same build keeps them", LocalRuntimePreferences.applyEngineBuild(prefs, runtime, "81bc6b83"))
        assertNotNull(read(prefs))

        assertTrue("a new build drops them", LocalRuntimePreferences.applyEngineBuild(prefs, runtime, "9f0e1d2c"))
        assertNull(read(prefs))
        assertEquals("9f0e1d2c", prefs[LocalRuntimePreferences.Keys.engineBuild(runtime)])
    }

    @Test
    fun `unreadable stored samples are learnt again`() {
        val prefs = mutablePreferencesOf(LocalRuntimePreferences.Keys.speedSamples(runtime) to "not a map")

        assertNull(read(prefs))
        record(prefs, newTokens = 1_000, promptMs = 1_000)
        assertEquals(1_000.0, read(prefs)!!.prefillTokensPerSecond, 1e-9)
    }
}
