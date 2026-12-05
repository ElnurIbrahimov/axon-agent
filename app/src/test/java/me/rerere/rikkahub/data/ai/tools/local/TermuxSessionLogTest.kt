package me.rerere.rikkahub.data.ai.tools.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-10-29 P3 - session logs and their escape codes.
 *
 * A pane is a viewport: what scrolled away is unrecoverable, so a build's first error is gone by the
 * time the model looks. `pipe-pane` fixes that; these cases pin the naming, the shell command that
 * reads a range (one broadcast, with a size sentinel that doubles as "does the log exist"), and the
 * ANSI stripping that makes the result readable instead of a wall of `\u001B[0m`.
 */
class TermuxSessionLogTest {

    // ---- naming ----

    @Test
    fun theLogIsNamedAfterTheSession() {
        assertEquals(
            "${TermuxSessionLog.DIR}/rk_coder_deadbeef.log",
            TermuxSessionLog.pathFor("rk_coder_deadbeef"),
        )
        assertTrue(TermuxSessionLog.DIR.endsWith("/.rikkahub/exec"))
    }

    @Test
    fun theLogDirectoryMatchesTheJobLandingZone() {
        // P4 records jobs beside these logs; one directory, one retention policy.
        assertEquals("$TERMUX_HOME/.rikkahub/exec", TermuxSessionLog.DIR)
    }

    // ---- read command ----

    @Test
    fun readCommandReportsSizeAndTheRequestedRange() {
        val cmd = TermuxSessionLog.readCommand("rk_x", fromLine = 3, maxLines = 10)
        assertTrue("a size sentinel lets us learn hasMore/exists in the same call", cmd.contains("RKLOG|"))
        assertTrue(cmd.contains("wc -c"))
        assertTrue("the range must be expressed with sed -n", cmd.contains("sed -n '3,12p'"))
        assertTrue(cmd.contains("/.rikkahub/exec/rk_x.log"))
    }

    @Test
    fun readCommandClampsANonsenseRange() {
        assertTrue(TermuxSessionLog.readCommand("rk_x", fromLine = 1, maxLines = 0).contains("sed -n '1,1p'"))
        // From line 0 or less means the end of the log (TermuxSessionLogLiveTest runs it).
        assertTrue(TermuxSessionLog.readCommand("rk_x", fromLine = 0, maxLines = 0).contains("tail -n 1"))
    }

    @Test
    fun readCommandReportsAMissingFileInsteadOfFailing() {
        // A session from before this change has no log; the tool must fall back, not error.
        assertTrue(TermuxSessionLog.readCommand("rk_x", 1, 5).contains("RKLOG|missing"))
    }

    // ---- parse ----

    @Test
    fun parseReturnsTheSliceAndSize() {
        val out = "RKLOG|2048\nline1\nline2\n"
        val slice = TermuxSessionLog.parseRead(out, fromLine = 1, maxLines = 10)!!
        assertEquals(2048L, slice.sizeBytes)
        assertEquals(listOf("line1", "line2"), slice.lines)
        assertTrue(!slice.hasMore)
    }

    @Test
    fun parseDetectsMoreWhenTheExtraLineArrives() {
        val out = "RKLOG|10\na\nb\nc\n"
        val slice = TermuxSessionLog.parseRead(out, fromLine = 1, maxLines = 2)!!
        assertEquals(listOf("a", "b"), slice.lines)
        assertTrue("the extra requested line is how hasMore is learned", slice.hasMore)
    }

    @Test
    fun parseOfAMissingLogIsNull() {
        assertNull(TermuxSessionLog.parseRead("RKLOG|missing\n", 1, 10))
        assertNull(TermuxSessionLog.parseRead("", 1, 10))
        assertNull("output without the sentinel is not a log read", TermuxSessionLog.parseRead("noise\nmore", 1, 10))
    }

    @Test
    fun parseOfAnEmptyRangeStillReportsTheLog() {
        // A range past the end is an empty page, not an error and not "no log".
        val slice = TermuxSessionLog.parseRead("RKLOG|100\n", fromLine = 500, maxLines = 10)!!
        assertTrue(slice.lines.isEmpty())
        assertTrue(!slice.hasMore)
        assertEquals(100L, slice.sizeBytes)
    }

    // ---- trim ----

    @Test
    fun trimKeepsTheTailAndMarksTheCut() {
        val cmd = TermuxSessionLog.trimCommand("rk_x")
        assertTrue(cmd.contains("tail -c ${TermuxSessionLog.MAX_BYTES}"))
        assertTrue(cmd.contains("older output dropped"))
        assertTrue("rewrite via a temp file so a crash cannot truncate the log to nothing", cmd.contains(".clipped"))
    }

    // ---- ansi ----

    @Test
    fun stripRemovesColours() {
        assertEquals("red", TermuxSessionLog.stripAnsi("\u001B[31mred\u001B[0m"))
        assertEquals("bold green", TermuxSessionLog.stripAnsi("\u001B[1;32mbold green\u001B[0m"))
    }

    @Test
    fun stripRemovesCursorAndEraseSequences() {
        assertEquals("text", TermuxSessionLog.stripAnsi("\u001B[2K\u001B[1Gtext"))
        assertEquals("hidden", TermuxSessionLog.stripAnsi("\u001B[?25lhidden\u001B[?25h"))
    }

    @Test
    fun stripUnwrapsOsc8Hyperlinks() {
        val bel = "\u001B]8;;https://example.com\u0007label\u001B]8;;\u0007"
        assertEquals("label", TermuxSessionLog.stripAnsi(bel))
        val st = "\u001B]8;;https://example.com\u001B\\label\u001B]8;;\u001B\\"
        assertEquals("label", TermuxSessionLog.stripAnsi(st))
    }

    @Test
    fun stripCollapsesCarriageReturnProgress() {
        assertEquals("10%50%100%", TermuxSessionLog.stripAnsi("10%\r50%\r100%"))
    }

    @Test
    fun stripLeavesPlainTextAlone() {
        val plain = "RUN  build.gradle.kts\nBUILD SUCCESSFUL in 6s\n"
        assertEquals(plain, TermuxSessionLog.stripAnsi(plain))
    }

    @Test
    fun stripHandlesAMixedLine() {
        val line = "\u001B[32m✓\u001B[0m test \u001B[1mPASSED\u001B[0m \u001B]8;;http://x\u0007link\u001B]8;;\u0007"
        assertEquals("✓ test PASSED link", TermuxSessionLog.stripAnsi(line))
    }

    // ---- pipe-pane argv ----

    @Test
    fun pipePaneCreatesTheDirectoryAndAppends() {
        val argv = TmuxOps.pipePaneArgv("rk_x").toList()
        assertEquals("pipe-pane", argv[0])
        assertTrue("`-o` makes re-issuing harmless", argv.contains("-o"))
        val command = argv.last()
        assertTrue(command.contains("mkdir -p"))
        assertTrue(command.contains("exec cat >>"))
        assertTrue(command.contains("/.rikkahub/exec/rk_x.log"))
    }

    @Test
    fun pipePaneQuotesThePathBecauseItRunsThroughSh() {
        // tmux hands the command to sh, so an unquoted path would be a shell-injection seam the
        // moment a session name (or the directory) contains anything unusual.
        val command = TmuxOps.pipePaneArgv("rk_x").last()
        assertTrue(
            "the log path must be a single-quoted shell word",
            command.contains("'${TermuxSessionLog.DIR}/rk_x.log'"),
        )
    }
}
