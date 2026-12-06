package me.rerere.llamacpp

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LlamaCppNativeSmokeTest {

    @Test
    fun theCpuBackendRegistersFromTheNativeLibraryDir() {
        val dir = testNativeLibraryDir()
        val backends = LlamaCppJni.loadBackends(dir)
        // Nothing is linked in under GGML_BACKEND_DL, so this proves a libggml-cpu-*.so variant
        // was packaged, extracted to nativeLibraryDir and accepted by this CPU - the exact path
        // the app takes before its first model load.
        assertTrue("the CPU backend must register from $dir, got $backends", "CPU" in backends)
        // Idempotent: registering again would list the same backend twice.
        assertEquals(backends, LlamaCppJni.loadBackends(dir))
    }

    @Test
    fun nativeLibraryLoadsAndReportsCpuFeatures() {
        loadBackendsForTest()
        val info = LlamaCppJni.systemInfo()
        assertTrue("system info should not be blank", info.isNotBlank())
        // Every Arm build reports its detected feature set; this proves the real
        // llama.cpp build is linked rather than a stub.
        assertTrue("expected CPU feature flags in: $info", info.contains("="))
    }
}
