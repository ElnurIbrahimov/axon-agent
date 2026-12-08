package me.rerere.locallm

/**
 * How an earlier process of this app ended, reduced from the framework's `ApplicationExitInfo`
 * to what the launch sweep needs. The app maps the framework record (API 30+); this module only
 * sees this plain copy, so every decision below is ordinary JVM code.
 */
data class ProcessExit(
    val timestampMs: Long,
    val pid: Int,
    val kind: Kind,
    val description: String? = null,
) {
    enum class Kind {
        NATIVE_CRASH,
        LOW_MEMORY,

        /** Killed by signal 9 (`REASON_SIGNALED`). Some builds report a memory kill this way. */
        SIGKILL,
        OTHER,
    }
}

/**
 * When, and in which process, a durable marker was armed around risky native work. A fault in
 * native code kills the process before any Kotlin runs, so a marker written synchronously before
 * the work is the only trace that survives; the next launch reads how that process ended.
 */
data class ArmedWork(val armedAtMs: Long, val pid: Int) {
    fun encode(): String = "$armedAtMs|$pid"

    companion object {
        /** Null for anything [encode] did not write, the bare `true` the old markers held included. */
        fun decode(raw: Any?): ArmedWork? {
            val parts = (raw as? String)?.split('|') ?: return null
            if (parts.size != 2) return null
            val armedAt = parts[0].toLongOrNull() ?: return null
            val pid = parts[1].toIntOrNull() ?: return null
            return ArmedWork(armedAt, pid)
        }
    }
}

/**
 * One LiteRT GPU crash marker as the launch sweep sees it. The key carries the runtime version,
 * the accelerator and the model file; [armed] is null for a marker this version did not write.
 */
data class GpuCrashMarker(
    val key: String,
    val accelerator: String,
    val modelFile: String,
    val armed: ArmedWork?,
)

/** What the launch sweep concludes from the exits the system recorded. */
object NativeExitSweep {

    /**
     * The recorded end of the process that armed [work]: the same pid, at or after the arm time.
     * Pids start over after a reboot, so for work armed before the current boot ([bootAtMs]) only
     * an exit from before that boot can be its end. Null when the system kept no record of it.
     */
    fun exitOf(work: ArmedWork, exits: List<ProcessExit>, bootAtMs: Long): ProcessExit? =
        exits.filter {
            it.pid == work.pid && it.timestampMs >= work.armedAtMs &&
                (work.armedAtMs >= bootAtMs || it.timestampMs < bootAtMs)
        }.minByOrNull { it.timestampMs }

    /** A model load that a memory kill (the low-memory killer's, or a signal 9) or a native
     *  crash ended. */
    fun loadKillOf(work: ArmedWork, exits: List<ProcessExit>, bootAtMs: Long): ProcessExit? =
        exitOf(work, exits, bootAtMs)?.takeIf {
            it.kind == ProcessExit.Kind.LOW_MEMORY || it.kind == ProcessExit.Kind.SIGKILL ||
                it.kind == ProcessExit.Kind.NATIVE_CRASH
        }

    /**
     * The GPU crash this launch should record, if any.
     *
     * A marker counts only when the process that armed it ended in a native crash: a low-memory
     * kill, a signal 9, a swipe-away, a force stop, an ANR, a clean exit, any other reason or no
     * record at all says nothing about the GPU. Markers cover a load and a whole turn. Then, for
     * crashes no marker explains, a native crash whose description names the LiteRT library,
     * recorded after [sinceMs], counts when the last load ran on a non-CPU accelerator (whether
     * the system puts the library name there is checked on the phone). [sinceMs] is the later of
     * the install time and the newest exit an earlier sweep handled, so each crash is acted on
     * once and one from an older build never is. The newest crash wins. The caller clears every
     * marker it passed in, whatever this returns.
     */
    fun inferGpuCrash(
        markers: List<GpuCrashMarker>,
        exits: List<ProcessExit>,
        bootAtMs: Long,
        sinceMs: Long,
        lastUsedAccelerator: String?,
        sdkVersion: String,
        appVersion: String,
    ): InferredGpuCrash? {
        val explained = mutableListOf<ProcessExit>()
        val fromMarkers = markers.mapNotNull { marker ->
            val armed = marker.armed ?: return@mapNotNull null
            val exit = exitOf(armed, exits, bootAtMs) ?: return@mapNotNull null
            explained += exit
            if (exit.kind == ProcessExit.Kind.NATIVE_CRASH) exit to marker.accelerator else null
        }
        val unexplained = if (lastUsedAccelerator != null && lastUsedAccelerator != "CPU") {
            exits.filter { exit ->
                exit.timestampMs > sinceMs &&
                    exit.kind == ProcessExit.Kind.NATIVE_CRASH &&
                    exit.description?.contains("liblitertlm", ignoreCase = true) == true &&
                    exit !in explained
            }.map { it to lastUsedAccelerator }
        } else {
            emptyList()
        }
        val (exit, accelerator) = (fromMarkers + unexplained).maxByOrNull { it.first.timestampMs }
            ?: return null
        return InferredGpuCrash(sdkVersion, appVersion, exit.timestampMs, accelerator)
    }
}
