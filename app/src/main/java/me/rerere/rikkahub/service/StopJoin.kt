package me.rerere.rikkahub.service

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** How long Stop waits for a cancelled turn's jobs before it returns anyway. */
internal const val STOP_JOIN_TIMEOUT_MS = 5_000L

/** True when every job in [jobs] ended within [timeoutMs]. */
internal suspend fun joinWithin(jobs: List<Job>, timeoutMs: Long): Boolean =
    withTimeoutOrNull(timeoutMs) { jobs.joinAll(); true } ?: false

/**
 * Stop's join and pending-tool repair. A tool blocked in withContext(IO) (an OkHttp execute, a
 * JSch read) cannot be interrupted, so an unbounded join kept the chat "generating" until that
 * call timed out, and the notification's goAsync Stop risked a background ANR. The jobs get
 * [timeoutMs]: when they end in time [repair] runs before this returns (true); otherwise this
 * returns false and [repair] runs from [background] once they do end, never while the job can
 * still write its tools. Both run under NonCancellable, so a caller cancelled mid-join (leaving
 * the chat right after Stop) still gets its repair.
 */
internal suspend fun joinThenRepair(
    jobs: List<Job>,
    timeoutMs: Long,
    background: CoroutineScope,
    repair: suspend () -> Unit,
): Boolean = withContext(NonCancellable) {
    if (joinWithin(jobs, timeoutMs)) {
        repair()
        true
    } else {
        background.launch(NonCancellable) {
            jobs.joinAll()
            runCatching { repair() }
                .onFailure { e -> runCatching { Log.w("StopJoin", "deferred pending-tool repair failed", e) } }
        }
        false
    }
}
