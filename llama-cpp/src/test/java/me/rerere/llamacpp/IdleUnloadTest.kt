package me.rerere.llamacpp

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import me.rerere.locallm.MemoryTrim
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicReference

/**
 * A model llama.cpp loaded stayed loaded for the rest of the process after a single chat or helper
 * call: gigabytes Android cannot take back, in an app it then stops first. It now goes once nothing
 * used it for the idle window, when Android asks for memory, and before LiteRT loads, but never
 * under a load or a generation, which run under the provider's load lock. A warm chat is spared:
 * from Android 14 the request for memory comes at every switch to another app.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class IdleUnloadTest {

    private val idle = CHAT_HOLD_IDLE_MS
    private val grace = MemoryTrim.WARM_CHAT_GRACE_MS
    private val retry = IdleUnload.LOCK_RETRY_MS
    private val minute = 60_000L

    private class CountingFrees : LlamaCppNative by NoopNative() {
        var frees = 0

        override fun freeModel(handle: Long) {
            frees++
        }
    }

    /** The provider's parts around a runtime: its load lock, the path it believes loaded, and the
     *  idle unload, all on the test's clock. */
    private class Rig(scope: TestScope) {
        val native = CountingFrees()
        val runtime = LlamaCppRuntime(native, clockMs = { scope.testScheduler.currentTime }, fastCores = emptyList())
        val loadMutex = Mutex()
        val loadedPath = AtomicReference<String?>(null)
        val unloaded = mutableListOf<IdleUnload.Reason>()
        val unload = IdleUnload(
            runtime, loadMutex, loadedPath, scope.backgroundScope,
            clockMs = { scope.testScheduler.currentTime },
            io = UnconfinedTestDispatcher(scope.testScheduler),
            onUnloaded = { unloaded += it },
        )

        /** A helper's use as the provider makes it: counted from before the load lock until its
         *  generation is over, which replaces any chat's prompt in the cache. */
        suspend fun use(path: String = "/m/a.gguf") {
            unload.useStarted()
            try {
                loadMutex.withLock {
                    LlamaCppProvider.ensureLoaded(runtime, loadedPath, path, emptyList(), 0, { 12_000_000_000L })
                    runtime.generate("{}", 8, chat = false) { true }
                }
            } finally {
                unload.useEnded()
            }
        }

        /** A chat's turn as the provider runs it; [during] runs while it is under way. Its prompt
         *  stays warm afterwards (LlamaCppRuntime.holdsChat). */
        suspend fun chat(during: () -> Unit = {}) {
            unload.useStarted()
            runtime.chatStarted()
            try {
                loadMutex.withLock {
                    LlamaCppProvider.ensureLoaded(runtime, loadedPath, "/m/a.gguf", emptyList(), 0, { 12_000_000_000L })
                    runtime.generate("{}", 8, chat = true) { true }
                    during()
                }
            } finally {
                runtime.chatEnded()
                unload.useEnded()
            }
        }
    }

    private fun TestScope.after(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    @Test
    fun `a model nothing uses goes once the idle window has passed`() = runTest {
        val rig = Rig(this)
        rig.use()

        after(idle - 1)
        assertEquals("still loaded within the window", "/m/a.gguf", rig.runtime.loadedModelPath)

        after(2)
        assertNull(rig.runtime.loadedModelPath)
        assertNull("the next turn loads it again", rig.loadedPath.get())
        assertEquals(1, rig.native.frees)
        assertEquals(listOf(IdleUnload.Reason.IDLE), rig.unloaded)
    }

    @Test
    fun `a new use calls the idle unload off, and the window starts again as it ends`() = runTest {
        val rig = Rig(this)
        rig.use()
        after(idle - 1_000)

        rig.use()
        after(idle - 1_000)
        assertEquals("the second use started the window again", "/m/a.gguf", rig.runtime.loadedModelPath)

        after(2_000)
        assertNull(rig.runtime.loadedModelPath)
        assertEquals(1, rig.native.frees)
    }

    @Test
    fun `a use under way is never unloaded under, by the clock, by Android or by another engine`() = runTest {
        val rig = Rig(this)
        rig.use()

        // A helper's call begins: counted, then holding the load lock while it loads and generates.
        rig.unload.useStarted()
        rig.loadMutex.lock()
        after(2 * idle)
        rig.unload.memoryLow()
        runCurrent()
        assertFalse(rig.unload.release(IdleUnload.Reason.OTHER_ENGINE))
        assertEquals("/m/a.gguf", rig.runtime.loadedModelPath)
        assertEquals(0, rig.native.frees)

        // Android asked meanwhile, and no chat is warm: the model goes as the call ends.
        rig.loadMutex.unlock()
        rig.unload.useEnded()
        runCurrent()
        assertNull(rig.runtime.loadedModelPath)
        assertEquals(listOf(IdleUnload.Reason.MEMORY), rig.unloaded)
    }

    @Test
    fun `with nothing warm Android's request and another engine's load unload at once`() = runTest {
        val rig = Rig(this)
        rig.use()
        rig.unload.memoryLow()
        runCurrent()
        assertNull(rig.runtime.loadedModelPath)
        assertNull(rig.loadedPath.get())

        rig.use("/m/b.gguf")
        assertTrue(rig.unload.release(IdleUnload.Reason.OTHER_ENGINE))
        assertNull(rig.runtime.loadedModelPath)
        assertFalse("nothing is left to give back", rig.unload.release(IdleUnload.Reason.OTHER_ENGINE))
        assertEquals(listOf(IdleUnload.Reason.MEMORY, IdleUnload.Reason.OTHER_ENGINE), rig.unloaded)
        assertEquals(2, rig.native.frees)
    }

    @Test
    fun `Android's request leaves a warm chat at most five more minutes`() = runTest {
        val rig = Rig(this)
        rig.chat()
        after(minute)

        rig.unload.memoryLow()
        runCurrent()
        assertEquals("the chat's next turn still finds its prompt", "/m/a.gguf", rig.runtime.loadedModelPath)

        after(grace - 1)
        assertEquals("/m/a.gguf", rig.runtime.loadedModelPath)
        after(2)
        assertNull("five minutes after the request, not fourteen", rig.runtime.loadedModelPath)
        assertEquals(listOf(IdleUnload.Reason.MEMORY), rig.unloaded)
    }

    @Test
    fun `a warm chat whose hold ends sooner than that keeps the sooner end`() = runTest {
        val rig = Rig(this)
        rig.chat()
        after(idle - 2 * minute)

        rig.unload.memoryLow()
        runCurrent()
        after(2 * minute + 1)
        assertNull(rig.runtime.loadedModelPath)
        assertEquals(1, rig.native.frees)
    }

    @Test
    fun `Android's request during a chat leaves its prompt the grace after it ends`() = runTest {
        val rig = Rig(this)
        rig.chat(during = { rig.unload.memoryLow() })
        runCurrent()
        assertEquals("the reply just ended: its follow-up reads only what is new", "/m/a.gguf", rig.runtime.loadedModelPath)

        after(grace - 1)
        assertEquals("/m/a.gguf", rig.runtime.loadedModelPath)
        after(2)
        assertNull(rig.runtime.loadedModelPath)
        assertEquals(listOf(IdleUnload.Reason.MEMORY), rig.unloaded)
    }

    @Test
    fun `another engine's load does not take a warm chat, nor one waiting for the model`() = runTest {
        val rig = Rig(this)
        rig.chat()
        assertFalse("a warm chat stays", rig.unload.release(IdleUnload.Reason.OTHER_ENGINE))
        assertEquals("/m/a.gguf", rig.runtime.loadedModelPath)

        // A helper's generation replaced the chat's prompt: nothing warm is left to keep.
        rig.use()
        rig.runtime.chatStarted()
        assertFalse("a chat waiting for the model keeps it", rig.unload.release(IdleUnload.Reason.OTHER_ENGINE))
        rig.runtime.chatEnded()
        assertTrue(rig.unload.release(IdleUnload.Reason.OTHER_ENGINE))
        assertNull(rig.runtime.loadedModelPath)
    }

    @Test
    fun `while another holder has the load lock nothing goes, and it tries again soon`() = runTest {
        val rig = Rig(this)
        rig.use()
        // A delete, or the saved-starts switch, holds the lock as Android asks for memory.
        rig.loadMutex.lock()
        rig.unload.memoryLow()
        runCurrent()
        assertEquals("/m/a.gguf", rig.runtime.loadedModelPath)

        rig.loadMutex.unlock()
        after(retry + 1)
        assertNull("half a minute later, not a whole window", rig.runtime.loadedModelPath)
        assertEquals(listOf(IdleUnload.Reason.MEMORY), rig.unloaded)
    }

    @Test
    fun `the idle clock the lock kept from running tries again soon too`() = runTest {
        val rig = Rig(this)
        rig.use()
        rig.loadMutex.lock()
        after(idle + 1)
        assertEquals("/m/a.gguf", rig.runtime.loadedModelPath)

        rig.loadMutex.unlock()
        after(retry)
        assertNull(rig.runtime.loadedModelPath)
        assertEquals(listOf(IdleUnload.Reason.IDLE), rig.unloaded)
    }
}
