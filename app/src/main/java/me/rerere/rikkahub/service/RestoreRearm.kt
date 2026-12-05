package me.rerere.rikkahub.service

import java.io.File

/** Left by a restore that swapped the database: its scheduled jobs and time triggers are not armed. */
internal const val CRON_REARM_MARKER = "cron-rearm-pending"

/**
 * After a restore swapped the database, the restored jobs, workflow time triggers and dated to-dos
 * carry times nothing armed on this phone (the old WorkManager requests and alarms belonged to the
 * old rows), so they never fired until the phone rebooted. Re-arms all three ([rearmTodos]: the
 * to-dos due in the next day, as at boot) and consumes [marker]; a failure throws and leaves the
 * marker for the next launch. True when it ran.
 */
internal suspend fun rearmAfterRestore(
    marker: File,
    rearmJobs: suspend () -> Unit,
    rearmTriggers: suspend () -> Unit,
    rearmTodos: suspend () -> Unit,
): Boolean {
    if (!marker.exists()) return false
    rearmJobs()
    rearmTriggers()
    rearmTodos()
    marker.delete()
    return true
}
