package me.rerere.locallm

import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.mutablePreferencesOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The launch-time reset: the runtime-version reset and the one-time GPU retry. The old crash
 * sweep wrote its CPU pin into the user's own switch, and a dismissed banner left no trace of
 * it, so no stored pin can be told from a choice: each is removed once.
 */
class StartupResetsTest {

    private val runtime = LocalRuntime.LiteRT
    private val keys = LocalRuntimePreferences.Keys
    private val sdk = "0.13.1"

    private fun reset(prefs: MutablePreferences, currentSdk: String = sdk) =
        LocalRuntimePreferences.applyStartupResets(prefs, runtime, currentSdk)

    private fun upgradedFromOldSweep(storedSdk: String = sdk) = mutablePreferencesOf(
        keys.forceCpu(runtime) to true,
        keys.crashRecovery(runtime) to "GPU",
        keys.accelerator(runtime) to "CPU",
        keys.sdkVersion(runtime) to storedSdk,
    )

    @Test
    fun `the old sweep's CPU pin is cleared once, with its banner and the stored accelerator`() {
        val prefs = upgradedFromOldSweep()
        val result = reset(prefs)

        assertTrue(result.gpuRetryRan)
        assertTrue(result.legacyCpuPinCleared)
        assertFalse(result.sdkChanged)
        assertNull(prefs[keys.forceCpu(runtime)])
        assertNull(prefs[keys.crashRecovery(runtime)])
        assertNull(prefs[keys.accelerator(runtime)])
        assertEquals(true, prefs[keys.gpuRetryV1(runtime)])
    }

    @Test
    fun `a CPU pin whose banner was dismissed is cleared too`() {
        val prefs = mutablePreferencesOf(
            keys.forceCpu(runtime) to true,
            keys.accelerator(runtime) to "CPU",
            keys.sdkVersion(runtime) to sdk,
        )
        val result = reset(prefs)

        assertTrue(result.gpuRetryRan)
        assertTrue(result.legacyCpuPinCleared)
        assertNull(prefs[keys.forceCpu(runtime)])
        assertNull(prefs[keys.accelerator(runtime)])
    }

    @Test
    fun `the user's GPU choice is kept`() {
        val prefs = mutablePreferencesOf(
            keys.forceCpu(runtime) to false,
            keys.sdkVersion(runtime) to sdk,
        )
        val result = reset(prefs)

        assertTrue(result.gpuRetryRan)
        assertFalse(result.legacyCpuPinCleared)
        assertEquals(false, prefs[keys.forceCpu(runtime)])
    }

    @Test
    fun `the retry runs only once`() {
        val prefs = upgradedFromOldSweep()
        reset(prefs)
        // The user then turns the CPU on themselves, and a crash banner appears again.
        prefs[keys.forceCpu(runtime)] = true
        prefs[keys.crashRecovery(runtime)] = "GPU"

        val second = reset(prefs)

        assertFalse(second.gpuRetryRan)
        assertFalse(second.legacyCpuPinCleared)
        assertEquals(true, prefs[keys.forceCpu(runtime)])
        assertEquals("GPU", prefs[keys.crashRecovery(runtime)])
    }

    @Test
    fun `an update that also changes the runtime version still finds the old pin`() {
        val prefs = upgradedFromOldSweep(storedSdk = "0.12.0")
        val result = reset(prefs, currentSdk = "0.20.1")

        assertTrue(result.sdkChanged)
        assertTrue(result.legacyCpuPinCleared)
        assertNull(prefs[keys.forceCpu(runtime)])
        assertEquals("0.20.1", prefs[keys.sdkVersion(runtime)])
    }

    @Test
    fun `a runtime version change drops the inferred crash and the last GPU start failure but not the user's switch`() {
        val prefs = mutablePreferencesOf(
            keys.forceCpu(runtime) to false,
            keys.gpuCrash(runtime) to InferredGpuCrash("0.12.0", "app@1", 5, "GPU").encode(),
            keys.gpuInitFailure(runtime) to GpuInitFailure(5, "no OpenCL").encode(),
            keys.sdkVersion(runtime) to "0.12.0",
            keys.gpuRetryV1(runtime) to true,
        )
        val result = reset(prefs, currentSdk = "0.20.1")

        assertTrue(result.sdkChanged)
        assertFalse(result.gpuRetryRan)
        assertNull(prefs[keys.gpuCrash(runtime)])
        assertNull(prefs[keys.gpuInitFailure(runtime)])
        assertEquals(false, prefs[keys.forceCpu(runtime)])
    }

    @Test
    fun `nothing changes on a normal launch`() {
        val prefs = mutablePreferencesOf(
            keys.forceCpu(runtime) to true,
            keys.accelerator(runtime) to "CPU",
            keys.sdkVersion(runtime) to sdk,
            keys.gpuRetryV1(runtime) to true,
        )
        val before = prefs.toPreferences()
        val result = reset(prefs)

        assertFalse(result.sdkChanged)
        assertFalse(result.gpuRetryRan)
        assertEquals(before, prefs.toPreferences())
    }
}
