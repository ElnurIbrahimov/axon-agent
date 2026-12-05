package me.rerere.rikkahub.data.ai.tools.local

import me.rerere.rikkahub.data.ai.tools.HardlineCommandGuard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-10-29 P2 - the hardline guard must see the line the shell will run, not each fragment.
 *
 * The regression this file exists for is one line long: `rm -r` (innocent) followed by `f /`
 * (innocent) used to type the exact command the guard refuses, because every send was checked on
 * its own. A guard that can be spelled around by splitting a word is not a floor.
 */
class TermuxLineBufferTest {

    private fun line(buffer: TermuxLineBuffer, session: String, text: String): String =
        (buffer.preview(session, text) as TermuxLineBuffer.Candidate.Ready).line

    @Test
    fun aCommandTypedInTwoPartsBecomesOneLine() {
        val buffer = TermuxLineBuffer()
        buffer.commit("s", "rm -r", submit = false)
        assertEquals("rm -rf /", line(buffer, "s", "f /"))
    }

    @Test
    fun theJoinedLineIsWhatTheGuardBlocks() {
        // The split halves pass on their own - that is the bug - and the joined line must not.
        assertNull(HardlineCommandGuard.checkCommand("rm -r"))
        assertNull(HardlineCommandGuard.checkCommand("f /"))
        val buffer = TermuxLineBuffer()
        buffer.commit("s", "rm -r", submit = false)
        val joined = line(buffer, "s", "f /")
        assertNotNull(
            "the accumulated line must be refused where the fragments were not",
            HardlineCommandGuard.checkCommand(joined),
        )
    }

    @Test
    fun submittingClearsTheLine() {
        val buffer = TermuxLineBuffer()
        buffer.commit("s", "ls -la", submit = true)
        assertEquals("", buffer.pendingOf("s"))
        assertEquals("echo hi", line(buffer, "s", "echo hi"))
    }

    @Test
    fun aBlockedLineNeverBecomesPending() {
        // The caller guards the preview and, on refusal, does not commit. The buffer must describe
        // the pty truthfully, so a refused send leaves it untouched.
        val buffer = TermuxLineBuffer()
        buffer.commit("s", "rm -r", submit = false)
        val refused = line(buffer, "s", "f /")
        assertNotNull(HardlineCommandGuard.checkCommand(refused))
        assertEquals("rm -r", buffer.pendingOf("s"))
    }

    @Test
    fun ctrlCAbandonsTheLine() {
        val buffer = TermuxLineBuffer()
        buffer.commit("s", "rm -r", submit = false)
        buffer.invalidate("s") // send-keys C-c
        assertEquals("", buffer.pendingOf("s"))
        assertEquals("ls", line(buffer, "s", "ls"))
    }

    @Test
    fun aLineOverTheCapIsRefusedNotTruncated() {
        val buffer = TermuxLineBuffer(maxChars = 16)
        buffer.commit("s", "0123456789", submit = false)
        assertEquals(
            "a truncated guard input would be a guard bypass",
            TermuxLineBuffer.Candidate.TooLong,
            buffer.preview("s", "0123456789"),
        )
        // and the refusal did not consume anything
        assertEquals("0123456789", buffer.pendingOf("s"))
    }

    @Test
    fun aMultiLinePasteKeepsOnlyTheTrailingFragment() {
        val buffer = TermuxLineBuffer()
        buffer.commit("s", "first\nsecond\nthird", submit = false)
        assertEquals("third", buffer.pendingOf("s"))
    }

    @Test
    fun aPasteEndingInANewlineLeavesNothingPending() {
        val buffer = TermuxLineBuffer()
        buffer.commit("s", "echo a\necho b\n", submit = false)
        assertEquals("", buffer.pendingOf("s"))
    }

    @Test
    fun sessionsAreIndependent() {
        val buffer = TermuxLineBuffer()
        buffer.commit("a", "curl http://x", submit = false)
        buffer.commit("b", "ls", submit = false)
        assertEquals("curl http://x", buffer.pendingOf("a"))
        assertEquals("ls", buffer.pendingOf("b"))
        buffer.invalidate("a")
        assertEquals("", buffer.pendingOf("a"))
        assertEquals("ls", buffer.pendingOf("b"))
    }

    @Test
    fun aKeyThatEditsTheLineMakesItUnknownAndRefusesMoreText() {
        // The bypass: type "rm -rf ", press End - the buffer used to be wiped while the shell kept
        // the text - then type "/" with Enter. The guard saw only "/".
        val buffer = TermuxLineBuffer()
        buffer.commit("s", "rm -rf ", submit = false)
        buffer.applyKeys("s", listOf("End"))
        assertEquals(TermuxLineBuffer.Candidate.LineUnknown, buffer.preview("s", "/"))
    }

    @Test
    fun clearingTheLineMakesItKnownAgain() {
        val buffer = TermuxLineBuffer()
        buffer.commit("s", "rm -rf ", submit = false)
        buffer.applyKeys("s", listOf("End"))
        buffer.applyKeys("s", listOf("C-u"))
        assertEquals("ls", line(buffer, "s", "ls"))
    }

    @Test
    fun keysMayOnlyBeNamedKeys() {
        assertNull(TmuxKeys.rejection(listOf("C-c", "Enter", "Up", "Tab", "M-x", "F5", "Escape", "BSpace")))
        // tmux types an unrecognised key name as text, so a literal string is a whole command.
        assertNotNull(TmuxKeys.rejection(listOf("rm -rf ~", "Enter")))
        // A lone ';' ends the send-keys command and starts a new tmux command (run-shell, …).
        assertNotNull(TmuxKeys.rejection(listOf(";", "run-shell", "id")))
        // Bare characters are text and belong in `input`, where the guard reads them.
        assertNotNull(TmuxKeys.rejection(listOf("y")))
    }

    @Test
    fun thePendingLineSurvivesBetweenSends() {
        // Three fragments, one command - the shape the old per-call guard could never see.
        val buffer = TermuxLineBuffer()
        buffer.commit("s", "curl ", submit = false)
        buffer.commit("s", "http://example.com ", submit = false)
        assertEquals("curl http://example.com -o x", line(buffer, "s", "-o x"))
        assertTrue(buffer.pendingOf("s") == "curl http://example.com ")
    }
}
