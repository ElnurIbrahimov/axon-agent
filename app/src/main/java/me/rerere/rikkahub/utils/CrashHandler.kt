package me.rerere.rikkahub.utils

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.content.edit
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

private const val TAG = "CrashHandler"
private const val PREFS_NAME = "crash_handler"
private const val KEY_CRASHED = "crashed"
private const val KEY_STACKTRACE = "stacktrace"
private const val KEY_LAST_EXIT_TS = "last_exit_ts"
private const val MAX_STACKTRACE_LENGTH = 8000

/** How much of an ANR trace is read; the main thread's stack sits near its start. */
private const val MAX_TRACE_READ = 256 * 1024

object CrashHandler {
    /** Activities started and not yet stopped: above zero, the owner is looking at the app. */
    private val startedActivities = AtomicInteger(0)

    private object VisibleActivities : Application.ActivityLifecycleCallbacks {
        override fun onActivityStarted(activity: Activity) {
            startedActivities.incrementAndGet()
        }

        override fun onActivityStopped(activity: Activity) {
            startedActivities.decrementAndGet()
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityResumed(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) = Unit
    }

    fun install(context: Context) {
        val appContext = context.applicationContext
        (appContext as? Application)?.registerActivityLifecycleCallbacks(VisibleActivities)
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            Log.e(TAG, "Uncaught exception on thread ${thread.name}", throwable)
            markCrashed(appContext, thread, throwable)
            defaultHandler?.uncaughtException(thread, throwable)
        }
    }

    fun hasCrashed(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_CRASHED, false)
    }

    fun getStackTrace(context: Context): String? {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_STACKTRACE, null)
    }

    fun clearCrashed(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit { remove(KEY_CRASHED).remove(KEY_STACKTRACE) }
    }

    private fun markCrashed(context: Context, thread: Thread, throwable: Throwable) {
        // A stack trace can carry a credential in an argument or message
        // (an API key in a URL, a token in an exception text); scrub at write so every
        // reader - the safe-mode screen, support exports - sees the masked form only.
        val stackTrace = SecretRedaction.redactText(
            buildString {
                appendLine("Thread: ${thread.name}")
                appendLine(throwable.stackTraceToString())
            },
        ).take(MAX_STACKTRACE_LENGTH)
        val now = System.currentTimeMillis()
        val foreground = startedActivities.get() > 0
        val sinceStartMs = SystemClock.uptimeMillis() - Process.getStartUptimeMillis()
        // Every crash goes into the history; only one he saw, or a crash loop at launch, sends
        // the next launch to Safe Mode (CrashHistory.shouldEnterSafeMode).
        val safeMode = try {
            val dir = CrashHistory.dir(context)
            val previous = CrashHistory.list(dir).firstOrNull { it.kind == CrashHistory.KIND_CRASH }
            CrashHistory.record(dir, CrashHistory.Entry(now, CrashHistory.KIND_CRASH, foreground, sinceStartMs, stackTrace))
            CrashHistory.shouldEnterSafeMode(foreground, sinceStartMs, now, previous)
        } catch (e: Exception) {
            Log.e(TAG, "could not write the crash history; falling back to Safe Mode", e)
            true
        }
        if (!safeMode) return
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit(commit = true) {
                putBoolean(KEY_CRASHED, true)
                putString(KEY_STACKTRACE, stackTrace)
            } // commit() 同步写入，确保崩溃前写完
    }

    /** The crash, freeze and kill history, newest first. */
    fun history(context: Context): List<CrashHistory.Entry> = CrashHistory.list(CrashHistory.dir(context))

    /**
     * Adds what the system kept about earlier processes since the last look: ANRs (with the main
     * thread's stack) and the kills that explain why background work stopped. API 30+.
     */
    fun recordExitReasons(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        recordExitReasonsSince(context)
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun recordExitReasonsSince(context: Context) {
        val am = context.getSystemService(ActivityManager::class.java) ?: return
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val since = prefs.getLong(KEY_LAST_EXIT_TS, 0L)
        val exits = am.getHistoricalProcessExitReasons(context.packageName, 0, 16).filter { it.timestamp > since }
        if (exits.isEmpty()) return
        val dir = CrashHistory.dir(context)
        for (exit in exits.sortedBy { it.timestamp }) {
            val trace = if (exit.reason == ApplicationExitInfo.REASON_ANR) readTrace(exit) else null
            val entry = CrashHistory.exitEntry(exit.reason, exit.importance, exit.timestamp, exit.description, trace) ?: continue
            CrashHistory.record(dir, entry)
        }
        prefs.edit { putLong(KEY_LAST_EXIT_TS, exits.maxOf { it.timestamp }) }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun readTrace(exit: ApplicationExitInfo): String? = try {
        exit.traceInputStream?.bufferedReader()?.use { reader ->
            val buffer = CharArray(MAX_TRACE_READ)
            var read = 0
            while (read < buffer.size) {
                val n = reader.read(buffer, read, buffer.size - read)
                if (n < 0) break
                read += n
            }
            String(buffer, 0, read)
        }
    } catch (e: IOException) {
        Log.w(TAG, "could not read an ANR trace", e)
        null
    }
}
