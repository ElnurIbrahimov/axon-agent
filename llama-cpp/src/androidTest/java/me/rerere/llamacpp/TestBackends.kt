package me.rerere.llamacpp

import androidx.test.platform.app.InstrumentationRegistry

/** The test APK's own native library directory, where its libggml-cpu-*.so files are extracted. */
internal fun testNativeLibraryDir(): String =
    InstrumentationRegistry.getInstrumentation().targetContext.applicationInfo.nativeLibraryDir

/**
 * Registers ggml's backends the way [LlamaCppProvider] does for the app. Every test that loads
 * a model needs this first: with GGML_BACKEND_DL nothing is registered until it runs.
 */
internal fun loadBackendsForTest(): List<String> = LlamaCppJni.loadBackends(testNativeLibraryDir())
