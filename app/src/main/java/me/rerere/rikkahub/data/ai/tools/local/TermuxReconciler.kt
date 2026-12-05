package me.rerere.rikkahub.data.ai.tools.local

import android.content.Context
import android.util.Log
import me.rerere.rikkahub.data.ai.exec.ExecJob
import me.rerere.rikkahub.data.ai.exec.ExecJobStore
import me.rerere.rikkahub.data.ai.exec.ExecStatus
import me.rerere.rikkahub.data.ai.exec.ExecSurface

/**
 * Settles Termux job records whose end nobody reported. A finish broadcast can be lost (Axon was
 * killed, the phone rebooted, Termux died, a session was reaped), and a RUNNING record was then
 * kept and listed as live forever. One fixed, read-only probe reads every run folder's `exit`
 * file and process group and lists the tmux sessions; [decide] turns that into DONE, FAILED or
 * ORPHANED. The same call clears run folders, logs and temp files older than a week.
 */
internal object TermuxReconciler {
    private const val TAG = "TermuxReconciler"
    private const val SETTLE_GRACE_MS = 60_000L

    /** Prints `J|<run>|exit|<n>`, `J|<run>|alive` or `J|<run>|gone` per run folder, then `S|<session>`. */
    fun probeScript(runsDir: String = TermuxRuns.DIR, tmux: String = "$TERMUX_BIN/tmux"): String {
        val runs = TermuxSessionLog.shellWord(runsDir)
        return TermuxRuns.ALIVE_FN +
            "for d in $runs/*/; do [ -d \"\$d\" ] || continue; id=\$(basename \"\$d\"); " +
            "if [ -f \"\$d/exit\" ]; then echo \"J|\$id|exit|\$(cat \"\$d/exit\")\"; " +
            "elif axalive \"\$d\"; then echo \"J|\$id|alive\"; " +
            "else echo \"J|\$id|gone\"; fi; done; " +
            "\"${tmux}\" list-sessions -F '#{session_name}' 2>/dev/null | sed 's/^/S|/'; echo RKPROBE_DONE"
    }

    /** Old leftovers: finished run folders, session and job logs, transcription temp files. */
    fun cleanupScript(
        runsDir: String = TermuxRuns.DIR,
        logsDir: String = TermuxSessionLog.DIR,
        tmpDir: String = TranscribeStaging.DIR,
        ctxDir: String = TermuxChatShell.DIR,
        undoDir: String = TermuxUndo.TERMUX_DIR,
    ): String {
        val runs = TermuxSessionLog.shellWord(runsDir)
        // A run that took the wake lock and was killed before letting go (Android's process
        // killer) is found here, and the lock released once no holder is left.
        return TermuxRuns.ALIVE_FN + "had=0; " + TermuxRuns.releaseWakeScript(runs) +
            "for d in $runs/*/; do [ -d \"\$d\" ] || continue; " +
            "axalive \"\$d\" && continue; " +
            "[ -n \"\$(find \"\$d\" -maxdepth 0 -mtime +7 2>/dev/null)\" ] && rm -rf \"\$d\"; done; " +
            "find ${TermuxSessionLog.shellWord(logsDir)} -maxdepth 1 -name '*.log' -mtime +14 -delete 2>/dev/null; " +
            "find ${TermuxSessionLog.shellWord(tmpDir)} -maxdepth 1 -type f -mtime +1 -delete 2>/dev/null; " +
            "find ${TermuxSessionLog.shellWord(ctxDir)} -mindepth 1 -maxdepth 1 -type d -mtime +14 -exec rm -rf {} + 2>/dev/null; " +
            "find ${TermuxSessionLog.shellWord(undoDir)} -maxdepth 1 -name '*.tgz' -mtime +7 -delete 2>/dev/null; true"
    }

    sealed interface Probe {
        data class Exited(val code: Int?) : Probe
        data object Alive : Probe
        data object Gone : Probe
    }

    data class Snapshot(val runs: Map<String, Probe>, val sessions: Set<String>)

    /** Parse [probeScript]'s output; null when the probe did not finish. */
    fun parse(stdout: String): Snapshot? {
        if ("RKPROBE_DONE" !in stdout) return null
        val runs = HashMap<String, Probe>()
        val sessions = HashSet<String>()
        stdout.lineSequence().map { it.trim() }.forEach { line ->
            val f = line.split('|')
            when {
                f.size >= 3 && f[0] == "J" -> runs[f[1]] = when (f[2]) {
                    "exit" -> Probe.Exited(f.getOrNull(3)?.trim()?.toIntOrNull())
                    "alive" -> Probe.Alive
                    else -> Probe.Gone
                }
                f.size == 2 && f[0] == "S" -> sessions += f[1]
            }
        }
        return Snapshot(runs, sessions)
    }

    /** What a RUNNING job's record should become, given the snapshot; null keeps it RUNNING. */
    fun decide(job: ExecJob, snapshot: Snapshot, nowMs: Long = System.currentTimeMillis()): Pair<ExecStatus, Int?>? {
        if (job.status != ExecStatus.RUNNING) return null
        // A record is written just before its command is dispatched; give the run a minute to
        // appear before reading its absence as an end.
        val young = nowMs - job.startedAtMs < SETTLE_GRACE_MS
        return when (job.surface) {
            ExecSurface.TERMUX_ONESHOT -> {
                val runId = TermuxRuns.runIdOf(job.handle) ?: return ExecStatus.ORPHANED to null
                when (val probe = snapshot.runs[runId]) {
                    is Probe.Exited -> (if (probe.code == 0) ExecStatus.DONE else ExecStatus.FAILED) to probe.code
                    Probe.Alive -> null
                    // No folder at all: a capture that ended (the folder goes with it) before its
                    // record was settled, or one swept away; either way it is not running.
                    Probe.Gone, null -> if (young) null else ExecStatus.ORPHANED to null
                }
            }
            ExecSurface.TERMUX_SESSION ->
                if (young || job.handle != null && job.handle in snapshot.sessions) null else ExecStatus.ORPHANED to null
            else -> null
        }
    }

    /**
     * Probe Termux and settle every RUNNING Termux record it can. A no-op (no Termux call at all)
     * when nothing is RUNNING, so it is cheap to call from a list or a page.
     */
    suspend fun reconcile(context: Context, store: ExecJobStore) {
        val running = store.list(running = true).filter {
            it.surface == ExecSurface.TERMUX_ONESHOT || it.surface == ExecSurface.TERMUX_SESSION
        }
        if (running.isEmpty()) return
        if (TermuxIntegration.state(context) != TermuxIntegration.State.READY) return
        val res = runCommandCapture(context, "$TERMUX_BIN/bash", arrayOf("-c", probeScript()), TERMUX_HOME, 8_000L)
        val snapshot = (res as? CaptureResult.Success)?.stdout?.let(::parse) ?: return
        for (job in running) {
            val (status, code) = decide(job, snapshot) ?: continue
            try {
                // Settled only if still RUNNING: a Stop between the probe and now wins.
                store.finish(job.id, status, code, onlyIfRunning = true)
            } catch (e: Exception) {
                Log.w(TAG, "could not settle ${job.id}", e)
            }
        }
        runCommandCapture(context, "$TERMUX_BIN/bash", arrayOf("-c", cleanupScript()), TERMUX_HOME, 8_000L)
    }
}
