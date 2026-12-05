package me.rerere.rikkahub.data.ai.tools.local

import me.rerere.rikkahub.testsupport.HostBash
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Session logs, read and trimmed by a real bash. The trim replaced the file with `mv`, so the
 * `pipe-pane` writer kept appending to the deleted file and the log froze; a read could only page
 * from the start; a gone session's log read as alive.
 */
class TermuxSessionLogLiveTest {

    @Test
    fun `a trimmed log keeps growing`() {
        assumeTrue("needs a bash", HostBash.path != null)
        val dir = HostBash.tempDir()
        val log = "$dir/rk_x.log"
        File(log).writeText("old\n".repeat(10))
        // fd 3 is the pipe-pane writer: opened for append before the trim, written after it.
        val script = "exec 3>>'$log'; " +
            TermuxSessionLog.trimCommand("rk_x").replace("'${TermuxSessionLog.pathFor("rk_x")}'", "'$log'") +
            "; echo fresh >&3; exec 3>&-"
        HostBash.run(script)

        val text = File(log).readText(Charsets.UTF_8)
        assertTrue(text, text.contains("older output dropped"))
        assertTrue("the writer still reaches the file", text.trimEnd().endsWith("fresh"))
    }

    @Test
    fun `a tail read returns the last lines and where they start`() {
        assumeTrue("needs a bash", HostBash.path != null)
        val dir = HostBash.tempDir()
        val log = "$dir/job.log"
        File(log).writeText((1..50).joinToString("\n") { "line $it" }) // no final newline

        val out = HostBash.run(TermuxSessionLog.readPathCommand(log, fromLine = 0, maxLines = 6)).output
        val slice = TermuxSessionLog.parseRead(out, fromLine = 0, maxLines = 5)!!

        assertEquals(50, slice.totalLines)
        assertEquals(listOf("line 46", "line 47", "line 48", "line 49", "line 50"), slice.lines)
        assertEquals(46, slice.fromLine)
        assertFalse(slice.hasMore)
    }

    @Test
    fun `a page read reports the log's line count`() {
        val slice = TermuxSessionLog.parseRead("RKLOG|300|42\na\nb\n", fromLine = 1, maxLines = 10)!!
        assertEquals(42, slice.totalLines)
        assertEquals(listOf("a", "b"), slice.lines)
        // The old one-field header still parses.
        assertEquals(null, TermuxSessionLog.parseRead("RKLOG|10\na\n", 1, 10)!!.totalLines)
    }

    @Test
    fun `the liveness line is split off a log read`() {
        assertEquals("RKLOG|5|1\nhello" to true, splitAliveProbe("RKLOG|5|1\nhello\n\nRKALIVE=1\n").let { (b, a) -> b.trimEnd() to a })
        assertEquals(false, splitAliveProbe("RKLOG|5|1\nhello\nRKALIVE=0\n").second)
        assertEquals(null, splitAliveProbe("RKLOG|5|1\nhello\n").second)
    }

    @Test
    fun `tmux saying the session is gone is read as gone`() {
        // tmux answers a missing session with exit 1 and a message, not a Termux error.
        assertTrue(sessionGone(CaptureResult.Success("", "can't find session: rk_x", 1)))
        assertTrue(sessionGone(CaptureResult.Success("", "no server running on /data/.../default", 1)))
        assertTrue(sessionGone(CaptureResult.OtherError("can't find session: rk_x")))
        assertFalse(sessionGone(CaptureResult.Success("screen", "", 0)))
        assertFalse(sessionGone(CaptureResult.Timeout))
    }
}
