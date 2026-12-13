package me.rerere.rikkahub.data.ai.local

import android.content.ComponentCallbacks2
import android.content.res.Configuration
import android.util.Log

/**
 * Gives the on-device models' memory back when Android asks for it. From
 * [ComponentCallbacks2.TRIM_MEMORY_BACKGROUND] on (the app went to the background list, whose
 * biggest process the low-memory killer stops first) each of [releasers] runs: llama.cpp unloads
 * its model, or does so as the turn using it ends, and LiteRT closes an engine no turn holds. A
 * releaser that fails is logged through [onFailure]; the others still run.
 */
class LocalModelMemory(
    private val releasers: List<() -> Unit>,
    private val onFailure: (Throwable) -> Unit = { e -> Log.w(TAG, "giving an on-device model's memory back failed", e) },
) : ComponentCallbacks2 {

    override fun onTrimMemory(level: Int) {
        if (level < ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) return
        releasers.forEach { release ->
            try {
                release()
            } catch (e: Exception) {
                onFailure(e)
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) = Unit

    @Deprecated("Deprecated in Java")
    override fun onLowMemory() = Unit

    private companion object {
        const val TAG = "LocalModelMemory"
    }
}
