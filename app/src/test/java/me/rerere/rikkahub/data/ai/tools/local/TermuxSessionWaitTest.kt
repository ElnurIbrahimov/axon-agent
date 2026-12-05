package me.rerere.rikkahub.data.ai.tools.local

import me.rerere.rikkahub.testsupport.HostBash
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * The session wait, run by a real bash against a stand-in tmux. Waiting for a typed `make` used to
 * run out the whole clock (the pane only died with the shell), and every wait was a RUN_COMMAND
 * round trip every 200 ms.
 */
class TermuxSessionWaitTest {

    private lateinit var dir: String
    private lateinit var tmux: String

    @Before
    fun setUp() {
        assumeTrue("needs a bash", HostBash.path != null)
        dir = HostBash.tempDir()
        // display-message answers from `status` (or `full` for the final RKSTATUS line); a missing
        // `status` is a session tmux cannot find. capture-pane prints `screen`.
        tmux = "$dir/tmux"
        File(tmux).writeText(
            "#!/bin/bash\n" +
                "case \"\$1\" in\n" +
                "  display-message) [ -f '$dir/status' ] || exit 1; f=\"\${@: -1}\"; " +
                "case \"\$f\" in RKSTATUS*) printf 'RKSTATUS|%s\\n' \"\$(cat '$dir/full')\";; *) cat '$dir/status';; esac;;\n" +
                "  capture-pane) cat '$dir/screen';;\n" +
                "esac\n",
        )
        // The wait script runs "$t" itself: Linux needs the execute bit (git-bash on Windows runs any
        // #! file), else every wait reads as "gone".
        File(tmux).setExecutable(true)
        File(dir, "screen").writeText("~ \$ make\nbuilding\n")
    }

    private fun state(status: String, full: String) {
        File(dir, "status").writeText(status + "\n")
        File(dir, "full").writeText(full)
    }

    private fun wait(mode: TermuxSessionWait.Mode, pattern: String? = null, seq0: Long? = null, timeoutS: Long = 3): TermuxSessionWait.Outcome {
        val args = TermuxSessionWait.args(tmux, "rk_x", 40, timeoutS, mode, pattern, seq0)
        val r = HostBash.run(TermuxSessionWait.SCRIPT, "axon-wait", *args.toTypedArray(), timeoutSeconds = 30)
        return TermuxSessionWait.parse(r.output) ?: error("no outcome in: ${r.output}")
    }

    @Test
    fun `a typed command's end is seen when the prompt comes back, with its exit code`() {
        state("0|6|2", "0||bash|6|2")

        val outcome = wait(TermuxSessionWait.Mode.EXIT, seq0 = 5)

        assertEquals("prompt", outcome.reason)
        val capture = TermuxSessionWait.asCapture(outcome)
        assertEquals("EXITED", capture.stderr)
        assertEquals(2, capture.exitCode)
        assertTrue(capture.stdout.contains("building"))
    }

    @Test
    fun `a still-running command waits out its time and reports no exit code`() {
        state("0|5|0", "0||make|5|0")

        val outcome = wait(TermuxSessionWait.Mode.EXIT, seq0 = 5, timeoutS = 1)

        assertEquals("timeout", outcome.reason)
        assertEquals(null, TermuxSessionWait.asCapture(outcome).exitCode)
    }

    @Test
    fun `an expected prompt ends the wait`() {
        state("0|5|0", "0||ssh|5|0")
        File(dir, "screen").writeText("user@host's password:")

        assertEquals("matched", wait(TermuxSessionWait.Mode.SETTLE, pattern = "password:").reason)
    }

    @Test
    fun `a quiet screen settles`() {
        state("0|5|0", "0||python|5|0")
        // A slow host (Git Bash on Windows) needs more than the phone's second to take four samples.
        assertEquals("settled", wait(TermuxSessionWait.Mode.SETTLE, timeoutS = 15).reason)
    }

    @Test
    fun `a session tmux cannot find is reported gone`() {
        assertEquals("gone", wait(TermuxSessionWait.Mode.SETTLE).reason)
    }

    @Test
    fun `the prompt count is split off a batched send`() {
        assertEquals(7L to "screen\nRKSTATUS|0||bash|7|0", splitSeq0("RKSEQ0|7\nscreen\nRKSTATUS|0||bash|7|0"))
        assertEquals(null to "screen", splitSeq0("screen"))
        val status = parsePaneStatusLine("RKSTATUS|0||bash|8|1")!!
        assertEquals(8L, status.seq)
        assertEquals(1, status.promptExitCode)
    }

    @Test
    fun `wait_for keeps the app's regex meaning`() {
        state("0|5|0", "0||pytest|5|0")
        File(dir, "screen").writeText("collected 3\n12 passed in 0.4s\nPassword:")
        assertEquals("matched", wait(TermuxSessionWait.Mode.SETTLE, pattern = "\\d+ passed").reason)
        assertEquals("matched", wait(TermuxSessionWait.Mode.SETTLE, pattern = "(?i)password:").reason)
        // `$` is the end of the screen, not of an earlier line.
        File(dir, "screen").writeText("~ \$ \nmake\nbuilding")
        assertEquals("timeout", wait(TermuxSessionWait.Mode.EXIT, pattern = "\\$ $", seq0 = 5, timeoutS = 1).reason)
    }
}
