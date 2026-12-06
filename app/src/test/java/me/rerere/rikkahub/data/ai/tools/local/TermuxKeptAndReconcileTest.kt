package me.rerere.rikkahub.data.ai.tools.local

import me.rerere.rikkahub.data.ai.exec.ExecJob
import me.rerere.rikkahub.data.ai.exec.ExecStatus
import me.rerere.rikkahub.data.ai.exec.ExecSurface
import me.rerere.rikkahub.testsupport.HostBash
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * A command's whole output stays in Termux and comes back as its start and end, so Termux's 100K
 * cut (which drops the start) never applies; and records whose end nobody reported are settled.
 */
class TermuxKeptAndReconcileTest {

    @Test
    fun `a large output is kept whole and returned as start and end`() {
        assumeTrue("needs a bash", HostBash.path != null)
        val base = HostBash.tempDir()
        val script = TermuxRuns.keptWrapperScript("ex_k1", "MARK", maxOut = 4_000, maxErr = 1_000, baseDir = base)
        val r = HostBash.run(script, "bash", "-c", "for i in \$(seq 1 5000); do echo line \$i; done; echo boom >&2; exit 3")

        val kept = TermuxRuns.parseKept(stripTerminationMarker(r.output, "MARK"), "ex_k1")!!
        assertEquals(3, kept.exitCode)
        assertTrue(kept.stdout.startsWith("line 1\n"))
        assertTrue(kept.stdout.trimEnd().endsWith("line 5000"))
        assertTrue(kept.stdout.contains("bytes omitted"))
        assertEquals("boom", kept.stderr.trim())
        assertTrue(kept.stdoutBytes > 40_000)
        // The whole stream is still there for exec_job_read.
        assertEquals(5000, File(base, "ex_k1/out").readLines(Charsets.UTF_8).size)
        assertEquals("3", File(base, "ex_k1/exit").readText(Charsets.UTF_8).trim())
    }

    @Test
    fun `the probe reports finished, live and vanished runs and the sessions`() {
        assumeTrue("needs a bash", HostBash.path != null)
        val base = HostBash.tempDir()
        File(base, "ex_done").mkdirs(); File(base, "ex_done/exit").writeText("0\n")
        File(base, "ex_dead").mkdirs(); File(base, "ex_dead/pgid").writeText("999999\n")
        val tmux = "$base/tmux"
        File(tmux).writeText("#!/bin/bash\nprintf 'rk_a\\nrk_b\\n'\n")
        // The probe runs "$tmux" itself: Linux needs the execute bit (git-bash on Windows does not).
        File(tmux).setExecutable(true)

        val snapshot = TermuxReconciler.parse(HostBash.run(TermuxReconciler.probeScript(base, tmux)).output)!!

        assertEquals(TermuxReconciler.Probe.Exited(0), snapshot.runs["ex_done"])
        assertEquals(TermuxReconciler.Probe.Gone, snapshot.runs["ex_dead"])
        assertEquals(setOf("rk_a", "rk_b"), snapshot.sessions)
    }

    private fun job(id: String, surface: ExecSurface, handle: String?, startedAtMs: Long = 0L) =
        ExecJob(id = id, surface = surface, command = "x", startedAtMs = startedAtMs, handle = handle)

    @Test
    fun `stuck records are settled from the snapshot`() {
        val snapshot = TermuxReconciler.Snapshot(
            runs = mapOf("ex_1" to TermuxReconciler.Probe.Exited(2), "ex_2" to TermuxReconciler.Probe.Alive, "ex_3" to TermuxReconciler.Probe.Gone),
            sessions = setOf("rk_live"),
        )
        val now = 10_000_000L
        assertEquals(ExecStatus.FAILED to 2, TermuxReconciler.decide(job("ex_1", ExecSurface.TERMUX_ONESHOT, "run:ex_1"), snapshot, now))
        assertNull("still running", TermuxReconciler.decide(job("ex_2", ExecSurface.TERMUX_ONESHOT, "run:ex_2"), snapshot, now))
        assertEquals(ExecStatus.ORPHANED to null, TermuxReconciler.decide(job("ex_3", ExecSurface.TERMUX_ONESHOT, "run:ex_3"), snapshot, now))
        assertEquals(ExecStatus.ORPHANED to null, TermuxReconciler.decide(job("s1", ExecSurface.TERMUX_SESSION, "rk_gone"), snapshot, now))
        assertNull(TermuxReconciler.decide(job("s2", ExecSurface.TERMUX_SESSION, "rk_live"), snapshot, now))
        // A run dispatched a moment ago may not have made its folder yet.
        assertNull(TermuxReconciler.decide(job("ex_4", ExecSurface.TERMUX_ONESHOT, "run:ex_4", startedAtMs = now - 5_000), snapshot, now))
    }

    @Test
    fun `a background run holds the wake lock while it works and lets it go at the end`() {
        assumeTrue("needs a bash", HostBash.path != null)
        val base = HostBash.tempDir()
        File(base, "bin").mkdirs()
        File(base, "bin/termux-wake-lock").writeText("#!/bin/bash\necho lock >> '$base/wake'\n")
        File(base, "bin/termux-wake-unlock").writeText("#!/bin/bash\necho unlock >> '$base/wake'\n")
        // A Windows path's drive colon would split PATH, so Git Bash gets its /c/... form.
        val script = "chmod +x '$base/bin/'*; b=\$(cygpath -u '$base/bin' 2>/dev/null || echo '$base/bin'); " +
            "export PATH=\"\$b:\$PATH\"; " +
            TermuxRuns.detachedScript("ex_w1", "sleep 0.3", "$base/logs/ex_w1.log", onDone = "echo \$ec > '$base/done'", baseDir = base)

        HostBash.run(script)
        val done = File(base, "done")
        repeat(100) { if (!done.exists() || done.readText(Charsets.UTF_8).isBlank()) Thread.sleep(50) }

        assertEquals("0", done.readText(Charsets.UTF_8).trim())
        assertEquals(listOf("lock", "unlock"), File(base, "wake").readLines(Charsets.UTF_8))
    }

    @Test
    fun `output that prints the separator cannot move stdout into stderr`() {
        assumeTrue("needs a bash", HostBash.path != null)
        val base = HostBash.tempDir()
        val script = TermuxRuns.keptWrapperScript("ex_k2", "MARK", maxOut = 4_000, maxErr = 1_000, baseDir = base)
        val r = HostBash.run(script, "bash", "-c", "echo before; echo AXONKEPT_ERR; echo after; echo oops >&2")

        val kept = TermuxRuns.parseKept(stripTerminationMarker(r.output, "MARK"), "ex_k2")!!
        assertTrue(kept.stdout, kept.stdout.contains("after"))
        assertEquals("oops", kept.stderr.trim())
    }

    @Test
    fun `a cut through a character leaves no broken half`() {
        assumeTrue("needs a bash", HostBash.path != null)
        val base = HostBash.tempDir()
        // 3-byte characters: a 1,000-byte head and 3,000-byte tail split them.
        val script = TermuxRuns.keptWrapperScript("ex_k3", "MARK", maxOut = 4_000, maxErr = 1_000, baseDir = base)
        val r = HostBash.run(script, "bash", "-c", "for i in \$(seq 1 4000); do printf '\\xe2\\x82\\xac'; done")

        val kept = TermuxRuns.parseKept(stripTerminationMarker(r.output, "MARK"), "ex_k3")!!
        assertTrue(kept.stdout.contains("bytes omitted"))
        assertFalse(kept.stdout.contains('\uFFFD'))
    }

    private fun wakeShims(base: String): String {
        File(base, "bin").mkdirs()
        File(base, "bin/termux-wake-lock").writeText("#!/bin/bash\necho lock >> '$base/wake'\n")
        File(base, "bin/termux-wake-unlock").writeText("#!/bin/bash\necho unlock >> '$base/wake'\n")
        return "chmod +x '$base/bin/'*; b=\$(cygpath -u '$base/bin' 2>/dev/null || echo '$base/bin'); export PATH=\"\$b:\$PATH\"; "
    }

    @Test
    fun `a stopped background run lets the wake lock go`() {
        assumeTrue("needs a bash", HostBash.path != null)
        val base = HostBash.tempDir()
        val shims = wakeShims(base)
        HostBash.run(shims + TermuxRuns.detachedScript("ex_w2", "sleep 30", "$base/logs/ex_w2.log", onDone = null, baseDir = base))
        val mark = File(base, "ex_w2/wake")
        repeat(100) { if (!mark.exists()) Thread.sleep(50) }
        assertTrue("the run marks itself a holder", mark.exists())

        val killed = HostBash.run(shims + TermuxRuns.killScript("ex_w2", base)).output

        assertTrue(killed, killed.contains("rk_killed"))
        assertEquals(listOf("lock", "unlock"), File(base, "wake").readLines(Charsets.UTF_8))
    }

    @Test
    fun `a holder that died without letting go is released by the cleanup`() {
        assumeTrue("needs a bash", HostBash.path != null)
        val base = HostBash.tempDir()
        val shims = wakeShims(base)
        File(base, "ex_dead").mkdirs()
        File(base, "ex_dead/pgid").writeText("999999\n")
        File(base, "ex_dead/wake").writeText("")

        HostBash.run(shims + TermuxReconciler.cleanupScript(base, "$base/logs", "$base/tmp"))

        assertEquals(listOf("unlock"), File(base, "wake").readLines(Charsets.UTF_8))
        assertFalse(File(base, "ex_dead/wake").exists())
        // No holder died: the user's own lock is left alone.
        HostBash.run(shims + TermuxReconciler.cleanupScript(base, "$base/logs", "$base/tmp"))
        assertEquals(listOf("unlock"), File(base, "wake").readLines(Charsets.UTF_8))
    }
}
