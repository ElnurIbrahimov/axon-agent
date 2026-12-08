package me.rerere.locallm.litert

import me.rerere.locallm.ArmedWork
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The runtime's GPU fallback memory, through the same store seam the runtime uses. Before, the
 * in-process CPU fallback was never reset and a stored marker forced the CPU on every load until
 * the runtime version changed; "Try GPU again" had nothing to call.
 */
class GpuFallbackStateTest {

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

    private val thisPid = 100
    private val earlierPid = 42
    private val key = "0.13.1|GPU|gemma.litertlm"

    private fun state(store: CrashMarkerStore, pid: Int = thisPid) =
        GpuFallbackState(store = store, pid = { pid }, clock = { 7_000L })

    @Test
    fun `the GPU is asked for unless the CPU is forced`() {
        val gpu = state(MapStore())
        assertEquals("GPU", gpu.requestedAccelerator(forceCpu = false))
        assertEquals("CPU", gpu.requestedAccelerator(forceCpu = true))
    }

    @Test
    fun `a CPU fallback lasts for this process only`() {
        val store = MapStore()
        val first = state(store)
        first.recordFallback("CPU")
        assertEquals("CPU", first.requestedAccelerator(forceCpu = false))

        // The next process starts with nothing but the store; a fallback is not a preference.
        assertEquals("GPU", state(store).requestedAccelerator(forceCpu = false))
    }

    @Test
    fun `resetGpuFallback clears the session fallback and every marker`() {
        val store = MapStore()
        store.map["0.13.1|GPU|old.litertlm"] = ArmedWork(1, earlierPid).encode()
        store.map["0.12.0|GPU|legacy.litertlm"] = true
        val gpu = state(store)
        gpu.recordFallback("CPU")

        gpu.reset()

        assertNull(gpu.sessionFallback)
        assertEquals("GPU", gpu.requestedAccelerator(forceCpu = false))
        assertTrue(store.map.isEmpty())
    }

    @Test
    fun `a reset keeps the marker of GPU work running right now`() {
        val store = MapStore()
        store.map["0.13.1|GPU|old.litertlm"] = ArmedWork(1, earlierPid).encode()
        val gpu = state(store)
        gpu.arm(key)

        gpu.reset()

        assertEquals(setOf(key), store.map.keys)
    }

    @Test
    fun `a reset that lands while a marker is being written keeps that marker`() {
        // The write is a disk commit; "Try GPU again" runs on another thread meanwhile. Without
        // one lock the reset saw no running work and deleted the marker being written.
        lateinit var gpu: GpuFallbackState
        var resetThread: Thread? = null
        val map = java.util.concurrent.ConcurrentHashMap<String, Any>()
        val store = object : CrashMarkerStore {
            override fun all(): Map<String, *> = HashMap(map)
            override fun put(key: String, value: String) {
                map[key] = value
                resetThread = Thread { gpu.reset() }.also {
                    it.start()
                    it.join(200)
                }
            }
            override fun remove(keys: Collection<String>) {
                keys.forEach { map.remove(it) }
            }
        }
        gpu = state(store)

        gpu.arm(key)
        resetThread!!.join()

        assertEquals(setOf(key), map.keys)
    }

    @Test
    fun `arm writes the time and this process, disarm removes it`() {
        val store = MapStore()
        val gpu = state(store)
        gpu.arm(key)
        assertEquals(ArmedWork(7_000L, thisPid), ArmedWork.decode(store.map[key]))
        assertFalse("its own marker is not an earlier process's", gpu.armedByEarlierProcess(key))

        gpu.disarm()
        assertTrue(store.map.isEmpty())
    }

    @Test
    fun `a marker an earlier process left is seen until the sweep clears it`() {
        val store = MapStore()
        store.map[key] = ArmedWork(1, earlierPid).encode()
        val gpu = state(store)
        assertTrue(gpu.armedByEarlierProcess(key))

        val markers = gpu.markersFromEarlierProcesses()
        assertEquals(1, markers.size)
        assertEquals("GPU", markers.single().accelerator)
        assertEquals("gemma.litertlm", markers.single().modelFile)
        assertEquals(ArmedWork(1, earlierPid), markers.single().armed)

        gpu.clear(markers.map { it.key })
        assertFalse(gpu.armedByEarlierProcess(key))
    }

    @Test
    fun `an old bare marker is handed to the sweep without an arm time and never forces the CPU`() {
        val store = MapStore()
        store.map[key] = true
        val gpu = state(store)
        assertFalse(gpu.armedByEarlierProcess(key))
        assertNull(gpu.markersFromEarlierProcesses().single().armed)
    }

    @Test
    fun `markers this process armed are not handed to the sweep`() {
        val store = MapStore()
        val gpu = state(store)
        gpu.arm(key)
        assertTrue(gpu.markersFromEarlierProcesses().isEmpty())
    }
}
