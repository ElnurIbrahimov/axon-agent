package me.rerere.locallm.litert

import me.rerere.locallm.AcceleratorProbe
import me.rerere.locallm.ArmedWork
import me.rerere.locallm.GpuCrashMarker

/** Durable storage for the GPU crash markers: SharedPreferences in the app, a map in tests. */
internal interface CrashMarkerStore {
    fun all(): Map<String, *>

    /** Must reach the disk before it returns: a native fault can beat an asynchronous write. */
    fun put(key: String, value: String)

    fun remove(keys: Collection<String>)
}

/**
 * The LiteRT runtime's memory of GPU trouble, kept apart from [LiteRtRuntime] so it is testable
 * without a device:
 *  - the in-process CPU fallback after a GPU start failed (this process only: a new process
 *    tries the GPU again);
 *  - the durable crash markers. A marker is armed, with the time and this process's pid, right
 *    before native work on the GPU and disarmed when that work returns. One still on disk at the
 *    next launch belongs to a process that died inside GPU work; the app's launch sweep reads how
 *    that process ended, and only a native crash counts against the GPU.
 */
internal class GpuFallbackState(
    private val store: CrashMarkerStore,
    private val pid: () -> Int,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** The accelerator a failed GPU start fell back to in this process, or null. */
    @Volatile
    var sessionFallback: String? = null
        private set

    /** Key of the marker this process has on disk now, so repeat arms skip the write. */
    @Volatile
    private var armedKey: String? = null

    /**
     * The accelerator to ask the engine for: the CPU when it was chosen or inferred, then this
     * process's fallback after a failed GPU start, then the GPU. What an earlier run ended up on
     * is not an input: a fallback recorded then is a fact about that run, not a preference.
     */
    fun requestedAccelerator(forceCpu: Boolean): String =
        if (forceCpu) AcceleratorProbe.pickLiteRt(forceCpu = true)
        else sessionFallback ?: AcceleratorProbe.pickLiteRt(forceCpu = false)

    fun recordFallback(accelerator: String) {
        sessionFallback = accelerator
    }

    /**
     * The accelerator a load of a model will ask for: [requestedAccelerator], except the CPU
     * while an earlier process's death in GPU work on that model awaits the launch sweep
     * ([armedByEarlierProcess] for the marker [keyFor] names on that accelerator).
     */
    fun acceleratorFor(forceCpu: Boolean, keyFor: (accelerator: String) -> String): String {
        val requested = requestedAccelerator(forceCpu)
        return if (requested != "CPU" && armedByEarlierProcess(keyFor(requested))) "CPU" else requested
    }

    // arm, disarm, clear and reset each read [armedKey] and write the store. They run on the
    // load thread, the SDK callback thread and the "Try GPU again" coroutine, so each runs whole
    // under one lock: a reset landing between a marker's write and [armedKey] would delete the
    // marker of work running now.

    fun arm(key: String) {
        synchronized(this) {
            if (armedKey == key) return
            store.put(key, ArmedWork(clock(), pid()).encode())
            armedKey = key
        }
    }

    fun disarm() {
        synchronized(this) {
            val key = armedKey ?: return
            armedKey = null
            store.remove(listOf(key))
        }
    }

    /** True when an earlier process left [key] armed and the launch sweep has not judged it yet
     *  (a process started in the background never runs the sweep). */
    fun armedByEarlierProcess(key: String): Boolean =
        ArmedWork.decode(store.all()[key])?.let { it.pid != pid() } == true

    /** Markers left by earlier processes; this process's own are skipped. A marker this version
     *  did not write comes back with a null [GpuCrashMarker.armed]. */
    fun markersFromEarlierProcesses(): List<GpuCrashMarker> {
        val me = pid()
        return store.all().mapNotNull { (key, value) ->
            val armed = ArmedWork.decode(value)
            if (armed != null && armed.pid == me) return@mapNotNull null
            // The key is "<runtime version>|<accelerator>|<model file>".
            val parts = key.split('|', limit = 3)
            GpuCrashMarker(
                key = key,
                accelerator = parts.getOrElse(1) { "GPU" },
                modelFile = parts.getOrElse(2) { key },
                armed = armed,
            )
        }
    }

    /** Drop [keys], except a marker armed by work running in this process right now. */
    fun clear(keys: Collection<String>) {
        synchronized(this) {
            val running = armedKey
            store.remove(keys.filter { it != running })
        }
    }

    /** "Try GPU again": forget this process's CPU fallback and every marker on disk. */
    fun reset() {
        synchronized(this) {
            sessionFallback = null
            clear(store.all().keys)
        }
    }
}
