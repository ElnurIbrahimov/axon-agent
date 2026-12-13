package me.rerere.rikkahub.data.ai.local

import android.content.ComponentCallbacks2
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Nothing gave an on-device model's memory back when Android asked for it: a model loaded once
 * stayed for the rest of the process, and an app holding gigabytes in the background is the one
 * the low-memory killer stops first.
 */
class LocalModelMemoryTest {

    @Test
    fun `from the background level on every engine is asked, one that fails included`() {
        val asked = mutableListOf<String>()
        val failures = mutableListOf<Throwable>()
        val memory = LocalModelMemory(
            listOf(
                {
                    asked += "llama.cpp"
                    throw IllegalStateException("the provider is not ready")
                },
                { asked += "LiteRT" },
            ),
            onFailure = { failures += it },
        )

        memory.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        // TRIM_MEMORY_RUNNING_LOW: the app is still in front.
        memory.onTrimMemory(10)
        assertEquals("only out of sight, or still in front: nothing goes", emptyList<String>(), asked)

        memory.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)
        assertEquals(listOf("llama.cpp", "LiteRT"), asked)
        assertEquals("the failure is reported, and the next engine still asked", 1, failures.size)

        // TRIM_MEMORY_COMPLETE: the app is next to be stopped.
        memory.onTrimMemory(80)
        assertEquals(listOf("llama.cpp", "LiteRT", "llama.cpp", "LiteRT"), asked)
    }
}
