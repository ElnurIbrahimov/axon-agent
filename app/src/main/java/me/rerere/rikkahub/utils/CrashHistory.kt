package me.rerere.rikkahub.utils

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import java.io.File
import java.io.IOException

/**
 * The last [MAX_ENTRIES] crashes, freezes (ANRs) and system kills, one small file each under
 * `no_backup/crash-history/`, newest kept. [CrashHandler] writes crashes as they happen; ANRs
 * and kills come from ApplicationExitInfo on the next launch. Safe Mode shows the list.
 */
object CrashHistory {
    const val KIND_CRASH = "crash"
    const val KIND_ANR = "anr"
    const val KIND_EXIT = "exit"
    const val MAX_ENTRIES = 10

    /** A crash this soon after the process started is a launch crash. */
    const val LAUNCH_WINDOW_MS = 20_000L

    /** Two launch crashes this close together are a crash loop. */
    const val REPEAT_WINDOW_MS = 10 * 60_000L

    private const val TAG = "CrashHistory"
    private const val DIR = "crash-history"
    private const val MAX_TEXT = 8000

    data class Entry(
        val timestampMs: Long,
        val kind: String,
        /** The app was on screen when it happened. */
        val foreground: Boolean,
        /** How long the process had been up; null for records the system kept. */
        val sinceStartMs: Long?,
        val text: String,
    )

    fun dir(context: Context): File = File(context.noBackupFilesDir, DIR)

    /** Writes [entry] and drops the oldest files past [MAX_ENTRIES]. */
    fun record(dir: File, entry: Entry) {
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("could not create ${dir.path}")
        File(dir, "${entry.timestampMs}-${entry.kind}.txt").writeText(
            buildString {
                appendLine("kind: ${entry.kind}")
                appendLine("time: ${entry.timestampMs}")
                appendLine("foreground: ${entry.foreground}")
                entry.sinceStartMs?.let { appendLine("since_start_ms: $it") }
                appendLine()
                append(entry.text.take(MAX_TEXT))
            },
            Charsets.UTF_8,
        )
        historyFiles(dir)
            .sortedByDescending { it.name.substringBefore('-').toLongOrNull() ?: 0L }
            .drop(MAX_ENTRIES)
            .forEach { old -> if (!old.delete()) Log.w(TAG, "could not drop ${old.name}") }
    }

    /** Every entry, newest first. */
    fun list(dir: File): List<Entry> = historyFiles(dir).mapNotNull(::parse).sortedByDescending { it.timestampMs }

    private fun historyFiles(dir: File): List<File> =
        dir.listFiles().orEmpty().filter { it.isFile && it.name.endsWith(".txt") }

    private fun parse(file: File): Entry? {
        val raw = try {
            file.readText(Charsets.UTF_8)
        } catch (e: IOException) {
            Log.w(TAG, "could not read ${file.name}", e)
            return null
        }
        val head = raw.substringBefore("\n\n")
        val fields = head.lines().associate { it.substringBefore(": ") to it.substringAfter(": ", "") }
        val time = fields["time"]?.toLongOrNull() ?: return null
        return Entry(
            timestampMs = time,
            kind = fields["kind"] ?: KIND_CRASH,
            foreground = fields["foreground"] == "true",
            sinceStartMs = fields["since_start_ms"]?.toLongOrNull(),
            text = raw.substringAfter("\n\n", ""),
        )
    }

    /**
     * Safe Mode is for a crash he saw, or a crash loop at launch. One crash in a background job
     * (a 3 a.m. worker, the Telegram service) no longer sends the next launch there.
     * [previousCrash] is the newest crash already in the history.
     */
    fun shouldEnterSafeMode(foreground: Boolean, sinceStartMs: Long, nowMs: Long, previousCrash: Entry?): Boolean {
        if (foreground) return true
        if (sinceStartMs >= LAUNCH_WINDOW_MS) return false
        val previous = previousCrash ?: return false
        val previousAtLaunch = (previous.sinceStartMs ?: Long.MAX_VALUE) < LAUNCH_WINDOW_MS
        return previousAtLaunch && nowMs - previous.timestampMs in 0..REPEAT_WINDOW_MS
    }

    /**
     * The history entry for one ApplicationExitInfo record ([reason] and [importance] are its raw
     * values), or null for exits that are no problem: his own swipe-away, an update, a Java crash
     * (already written by [CrashHandler]), or a cached process reclaimed for memory.
     */
    @RequiresApi(Build.VERSION_CODES.R)
    fun exitEntry(reason: Int, importance: Int, timestampMs: Long, description: String?, trace: String?): Entry? {
        val wasActive = importance < ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED
        val what = when (reason) {
            ApplicationExitInfo.REASON_ANR -> "not responding (ANR)"
            ApplicationExitInfo.REASON_CRASH_NATIVE -> "native crash"
            ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "failed to start"
            ApplicationExitInfo.REASON_LOW_MEMORY -> if (wasActive) "killed by the system for memory" else null
            ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> if (wasActive) "killed by the system for using too much CPU or battery" else null
            ApplicationExitInfo.REASON_SIGNALED -> if (wasActive) "killed by a signal" else null
            ApplicationExitInfo.REASON_DEPENDENCY_DIED -> if (wasActive) "stopped because something it depended on died" else null
            else -> null
        } ?: return null
        val foreground = importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE &&
            importance != ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE
        val text = buildString {
            appendLine(what)
            appendLine(if (foreground) "while on screen" else "while in the background (importance $importance)")
            description?.takeIf { it.isNotBlank() }?.let { appendLine(it) }
            trace?.let {
                appendLine()
                append(anrMainThread(it))
            }
        }
        return Entry(
            timestampMs = timestampMs,
            kind = if (reason == ApplicationExitInfo.REASON_ANR) KIND_ANR else KIND_EXIT,
            foreground = foreground,
            sinceStartMs = null,
            text = SecretRedaction.redactText(text).take(MAX_TEXT),
        )
    }

    /** The main thread's stack from an ANR trace (where the freeze is), else the trace's start. */
    fun anrMainThread(trace: String): String {
        val start = trace.indexOf("\n\"main\"")
        if (start < 0) return trace.take(MAX_TEXT)
        val section = trace.substring(start + 1)
        val end = section.indexOf("\n\n")
        return (if (end < 0) section else section.substring(0, end)).take(MAX_TEXT)
    }
}
