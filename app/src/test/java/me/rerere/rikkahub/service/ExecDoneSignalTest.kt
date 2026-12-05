package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.ai.exec.ExecJob
import me.rerere.rikkahub.data.ai.exec.ExecStatus
import me.rerere.rikkahub.data.ai.exec.ExecSurface
import me.rerere.rikkahub.data.ai.tools.local.wrapDetachedToLog
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A detached Termux job's end counts only from its own wrapper, carrying its one-time token. */
class ExecDoneSignalTest {

    private fun job(status: ExecStatus = ExecStatus.RUNNING, token: String? = "secret-1") = ExecJob(
        id = "ex_1",
        surface = ExecSurface.TERMUX_ONESHOT,
        command = "make",
        startedAtMs = 0L,
        status = status,
        doneToken = token,
    )

    @Test
    fun `only the job's own token finishes a running job`() {
        assertTrue(ExecDoneSignal.accepts(job(), "secret-1"))
        assertFalse("wrong token", ExecDoneSignal.accepts(job(), "secret-2"))
        assertFalse("no token recorded", ExecDoneSignal.accepts(job(token = null), "secret-1"))
        assertFalse("already finished", ExecDoneSignal.accepts(job(status = ExecStatus.STOPPED), "secret-1"))
    }

    @Test
    fun `the wrapper signals after the command and keeps its exit status`() {
        val line = ExecDoneSignal.broadcastLine("excp.rikkahub", "ex_1", "secret-1")
        assertTrue(line.contains("-n excp.rikkahub/me.rerere.rikkahub.service.ExecDoneReceiver"))
        assertTrue(line.contains("--es token secret-1"))
        assertTrue(line.contains("--ei exit \$ec"))
        // The signal runs in the job's wrapper after the child exits (TermuxRunsTest runs it), so the
        // command's own text - a trailing comment, an early exit - cannot skip it.
        val wrapped = wrapDetachedToLog("make all # build", "/tmp/ex_1.log", onDone = line, runId = "ex_1")
        assertTrue(wrapped.contains("am broadcast"))
        assertFalse("no signal without a token", wrapDetachedToLog("make", "/tmp/x.log", runId = "ex_2").contains("am broadcast"))
    }
}
