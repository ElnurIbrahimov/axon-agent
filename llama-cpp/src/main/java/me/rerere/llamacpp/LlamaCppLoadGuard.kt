package me.rerere.llamacpp

import android.content.Context
import androidx.core.content.edit
import me.rerere.locallm.ArmedWork
import me.rerere.locallm.LocalRuntimePreferences
import me.rerere.locallm.NativeExitSweep
import me.rerere.locallm.ProcessExit

/** What a llama.cpp load in progress wrote down: the model file and the context it planned. */
data class LoadMarker(val fileName: String, val nCtx: Int, val work: ArmedWork) {
    fun encode(): String = "${work.armedAtMs}|${work.pid}|$nCtx|$fileName"

    companion object {
        fun decode(raw: String?): LoadMarker? {
            val parts = raw?.split('|', limit = 4) ?: return null
            if (parts.size != 4) return null
            val armedAt = parts[0].toLongOrNull() ?: return null
            val pid = parts[1].toIntOrNull() ?: return null
            val nCtx = parts[2].toIntOrNull() ?: return null
            return LoadMarker(fileName = parts[3], nCtx = nCtx, work = ArmedWork(armedAt, pid))
        }
    }
}

/**
 * A durable record of a llama.cpp load in progress. Armed once the context size is planned,
 * right before the context is created, and disarmed when the first prompt reading after the load
 * returns (its first token, or its end however it ended). Creating the context and reading the
 * first prompt are where a model too big for the free memory gets the whole app killed by
 * Android, with nothing for Kotlin to catch; without a record the next launch planned the same
 * size and was killed again. The app's launch sweep reads how the process that left a marker
 * ended and, after a memory kill or a native crash, caps that model's context one size lower
 * for a week ([capAfter], [LocalRuntimePreferences.ContextCap]).
 */
class LlamaCppLoadGuard(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun arm(fileName: String, nCtx: Int) {
        val marker = LoadMarker(
            fileName = fileName,
            nCtx = nCtx,
            work = ArmedWork(System.currentTimeMillis(), android.os.Process.myPid()),
        )
        // commit, not apply: the kill this guards against can beat an asynchronous write.
        prefs.edit(commit = true) { putString(KEY, marker.encode()) }
    }

    /** Clears the marker: the load or its first prompt reading returned. */
    fun disarm() {
        if (!prefs.contains(KEY)) return
        prefs.edit(commit = true) { remove(KEY) }
    }

    /** A marker an earlier process left: that process ended during a load or the first prompt
     *  reading after it. This process's own marker (a load running now) is not returned. */
    fun markerFromEarlierProcess(): LoadMarker? =
        LoadMarker.decode(prefs.getString(KEY, null))
            ?.takeIf { it.work.pid != android.os.Process.myPid() }

    /** The launch sweep has judged [marker]: clear it, unless a load in this process has
     *  replaced it since. */
    fun clearEarlierMarker(marker: LoadMarker) {
        if (LoadMarker.decode(prefs.getString(KEY, null)) != marker) return
        disarm()
    }

    /** [fileName] was deleted: a marker naming it goes, so no launch caps a file that is gone. */
    fun forget(fileName: String) {
        if (namesFile(prefs.getString(KEY, null), fileName)) disarm()
    }

    companion object {
        private const val PREFS = "llamacpp_load_guard"
        private const val KEY = "load"

        /** Whether the stored marker [raw] is a load of [fileName]. */
        internal fun namesFile(raw: String?, fileName: String): Boolean = LoadMarker.decode(raw)?.fileName == fileName

        /**
         * The ceiling to remember after the process that left [marker] ended: one ladder rung
         * below the size it was loading, when a memory kill or a native crash ended it (see
         * [NativeExitSweep.loadKillOf]; [bootAtMs] is the current boot's start), with which of the
         * two it was. Null when it ended any other way, left no record, or had not planned a size
         * yet.
         */
        fun capAfter(
            marker: LoadMarker,
            exits: List<ProcessExit>,
            bootAtMs: Long,
        ): LocalRuntimePreferences.ContextCap? {
            if (marker.nCtx <= 0) return null
            val kill = NativeExitSweep.loadKillOf(marker.work, exits, bootAtMs) ?: return null
            val maxContext = ContextPlanner.stepDown(marker.nCtx)
            return LocalRuntimePreferences.ContextCap(
                maxContext = maxContext,
                failedContext = marker.nCtx,
                // Already at the smallest size: nothing smaller to load at, so it is not loaded.
                refusesLoad = maxContext >= marker.nCtx,
                atMs = kill.timestampMs,
                cause = if (kill.kind == ProcessExit.Kind.NATIVE_CRASH) {
                    LocalRuntimePreferences.ContextCap.Cause.CRASH
                } else {
                    LocalRuntimePreferences.ContextCap.Cause.MEMORY
                },
            )
        }
    }
}
