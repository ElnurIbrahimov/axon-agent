package me.rerere.locallm.litert

import android.content.ContextWrapper
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A LiteRT load read the free memory with llama.cpp's model still loaded, and refused with "close
 * other apps" when the memory to free was the app's own. The other engine now gives it back first.
 */
class LiteRtOtherEngineTest {

    private class Released : RuntimeException("the other engine was asked first")

    @Test
    fun `a load asks the other engine for its memory before the gate reads what is free`() = runBlocking {
        var asked = 0
        // A context that cannot say how much memory is free: the gate fails if it runs first.
        val runtime = LiteRtRuntime(ContextWrapper(null), beforeEngineLoad = {
            asked++
            throw Released()
        })

        val error = runCatching { runtime.ensureLoaded("/nowhere/model.litertlm") }.exceptionOrNull()

        assertTrue("the other engine was asked before anything else, got $error", error is Released)
        assertEquals(1, asked)
    }

    @Test
    fun `a turn on the engine loaded now asks the other engine for nothing`() {
        assertFalse("the engine it needs is loaded", LiteRtRuntime.asksOtherEngineFirst("/m/gemma.litertlm", "/m/gemma.litertlm"))
        assertTrue("another file's engine is built", LiteRtRuntime.asksOtherEngineFirst("/m/gemma.litertlm", "/m/qwen.litertlm"))
        assertTrue("no engine yet", LiteRtRuntime.asksOtherEngineFirst(null, "/m/qwen.litertlm"))
    }
}
