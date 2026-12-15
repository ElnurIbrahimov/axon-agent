package me.rerere.rikkahub.utils

import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Restarts the app in a fresh process: the launcher screen is asked for first, then this process
 * ends. A staged restore installs at the start, before anything opens the database. When the app
 * is not on screen Android does not let it open a screen, so it only ends; the next launch installs.
 */
object AppRestart {
    @Volatile
    private var scheduled = false

    fun now(context: Context) {
        val app = context.applicationContext
        runCatching {
            val launcher = app.packageManager.getLaunchIntentForPackage(app.packageName)?.component
            if (launcher != null) app.startActivity(Intent.makeRestartActivityTask(launcher))
        }.onFailure { Log.w(TAG, "could not ask for the launcher screen; the app only closes", it) }
        Runtime.getRuntime().exit(0)
    }

    /** [now] after [delayMs], once per process, on a thread of its own. */
    fun after(context: Context, delayMs: Long) {
        if (scheduled) return
        scheduled = true
        val app = context.applicationContext
        Thread({
            Thread.sleep(delayMs)
            now(app)
        }, "app-restart").apply { isDaemon = true }.start()
    }

    private const val TAG = "AppRestart"
}
