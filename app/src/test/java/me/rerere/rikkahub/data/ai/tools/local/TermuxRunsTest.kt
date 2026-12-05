package me.rerere.rikkahub.data.ai.tools.local

import me.rerere.rikkahub.testsupport.HostBash
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * The scripts every Termux call runs under, run by a real bash. Before them: a prompt waited for
 * the whole timeout and stayed alive after it; Stop and timeouts killed nothing; and a detached
 * job's finish signal was skipped by an early `exit`.
 */
class TermuxRunsTest {

    private lateinit var base: String

    @Before
    fun setUp() {
        assumeTrue("needs a bash", HostBash.path != null)
        base = HostBash.tempDir()
    }

    @Test
    fun `a command that asks a question gets end-of-input instead of waiting`() {
        val started = System.nanoTime()
        val r = HostBash.run(
            TermuxRuns.wrapperScript("r_stdin", "MARK-1", base),
            "bash", "-c", "read answer; echo got:[\$answer]; exit 4",
        )
        val seconds = (System.nanoTime() - started) / 1e9

        assertTrue("finished in ${seconds}s", r.finished && seconds < 10)
        assertTrue(r.output, r.output.contains("got:[]"))
        assertTrue(r.output.trimEnd().endsWith("MARK-1"))
        assertEquals(4, r.exitCode)
    }

    @Test
    fun `a finished command leaves no run folder behind`() {
        HostBash.run(TermuxRuns.wrapperScript("r_clean", "M", base), "bash", "-c", "true")
        assertTrue(!File(base, "r_clean").exists())
    }

    @Test
    fun `the kill script ends the whole process group`() {
        val process = HostBash.builder(
            HostBash.command(TermuxRuns.wrapperScript("r_kill", "M", base), "bash", "-c", "sleep 30 | cat; echo after"),
        ).start()
        process.outputStream.close()
        val pgid = File(base, "r_kill/pgid")
        repeat(100) { if (!pgid.exists()) Thread.sleep(50) }
        assertTrue("the run recorded its process group", pgid.exists())

        val kill = HostBash.run(TermuxRuns.killScript("r_kill", base))

        assertTrue(kill.output, kill.output.contains("rk_killed"))
        assertTrue("the command ended", process.waitFor(10, TimeUnit.SECONDS))
        assertTrue(!process.inputStream.readBytes().toString(Charsets.UTF_8).contains("after"))
    }

    @Test
    fun `killing a run that already ended says so`() {
        File(base, "r_gone").mkdirs()
        File(base, "r_gone/pgid").writeText("999999\n")
        assertTrue(HostBash.run(TermuxRuns.killScript("r_gone", base)).output.contains("rk_gone"))
        assertTrue(HostBash.run(TermuxRuns.killScript("r_none", base)).output.contains("rk_unknown"))
    }

    @Test
    fun `a detached job signals its end even when the command exits early`() {
        for ((id, command, expected) in listOf(
            Triple("ex_exit3", "echo hi; exit 3; echo never", "3"),
            Triple("ex_sete", "set -e; false; echo never", "1"),
        )) {
            val log = "$base/logs/$id.log"
            val r = HostBash.run(
                TermuxRuns.detachedScript(id, command, log, onDone = "echo done:\$ec > '$base/$id.signal'", baseDir = base),
            )
            assertTrue(r.output, r.output.contains("rikkahub_bg_pid="))
            val signal = File(base, "$id.signal")
            repeat(100) { if (!signal.exists() || signal.readText(Charsets.UTF_8).isBlank()) Thread.sleep(50) }

            assertEquals(id, "done:$expected", signal.readText(Charsets.UTF_8).trim())
            assertEquals(id, expected, File(base, "$id/exit").readText(Charsets.UTF_8).trim())
            assertTrue(!File(log).readText(Charsets.UTF_8).contains("never"))
        }
    }

    @Test
    fun `run ids that could escape the runs folder are refused`() {
        for (bad in listOf("../x", "a/b", "", "x y")) {
            assertTrue(bad, runCatchingIae { TermuxRuns.dirFor(bad) })
        }
        assertEquals("r_1", TermuxRuns.runIdOf("run:r_1"))
        assertEquals(null, TermuxRuns.runIdOf("12345"))
        assertEquals(null, TermuxRuns.runIdOf("run:../x"))
    }

    private fun runCatchingIae(block: () -> Unit): Boolean = try {
        block(); false
    } catch (e: IllegalArgumentException) {
        true
    }
}
