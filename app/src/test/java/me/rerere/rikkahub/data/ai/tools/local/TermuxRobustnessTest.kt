package me.rerere.rikkahub.data.ai.tools.local

import android.app.Application
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.exec.ExecJob
import me.rerere.rikkahub.data.ai.exec.ExecRetention
import me.rerere.rikkahub.data.ai.exec.ExecStatus
import me.rerere.rikkahub.data.ai.exec.ExecSurface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The Termux and job tools' edge cases from the 2026-11 review (B16). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TermuxRobustnessTest {

    private val context get() = RuntimeEnvironment.getApplication()

    @Test
    fun `a blocked command is refused before anything starts`() = runBlocking {
        // The safety floor ran after the tmux session was created and recorded as a job, so a
        // refused command still left a session and a job behind.
        val out = termuxSessionStartTool(context).execute(buildJsonObject { put("command", "rm -rf /") })
        val text = out.filterIsInstance<UIMessagePart.Text>().joinToString { it.text }
        assertTrue(text, text.contains("blocked_by_safety_floor"))
    }

    @Test
    fun `stopping a Termux command is not swallowed`() = runBlocking {
        // The catch-all turned the Stop button's cancellation into an ordinary error result, so
        // the caller carried on as if the command had answered.
        var carriedOn = false
        val job = launch {
            runCommandCapture(context, "/bin/true", emptyArray(), "/", timeoutMs = 30_000L)
            carriedOn = true
        }
        delay(300)
        job.cancelAndJoin()
        assertFalse("the code after the cancelled call must not run", carriedOn)
    }

    @Test
    fun `a running job is kept even when 20 newer ones finished`() {
        // The count cap applied to running jobs too: a long build started before 20 quick
        // commands lost its record, the only handle to work that is still alive.
        val now = 1_000_000_000L
        val running = ExecJob(id = "build", surface = ExecSurface.TERMUX_ONESHOT, command = "make", startedAtMs = now - 60_000L)
        val finished = (1..20).map {
            ExecJob(id = "j$it", surface = ExecSurface.TERMUX_ONESHOT, command = "ls", startedAtMs = now - 1_000L + it, status = ExecStatus.DONE)
        }
        val kept = ExecRetention.keep(finished + running, now).map { it.id }
        assertTrue(kept.toString(), "build" in kept)
    }

    @Test
    fun `a stop counts only when tmux confirms it`() {
        // Any answer from tmux counted as a stop, so "kill-session" failing with exit 1 still
        // marked the job stopped while it kept running.
        assertTrue(tmuxKillConfirmed(CaptureResult.Success("", "", 0)))
        assertFalse(tmuxKillConfirmed(CaptureResult.Success("", "error", 1)))
        assertTrue("already gone is what we wanted", tmuxKillConfirmed(CaptureResult.Success("", "can't find session: x", 1)))
        assertTrue(tmuxKillConfirmed(CaptureResult.OtherError("no server running on /tmp/tmux-0/default")))
        assertFalse(tmuxKillConfirmed(CaptureResult.Timeout))
    }

    @Test
    fun `an exit tmux did not report stays unknown`() {
        // A pane that died without a status (an old tmux) was reported as exit 0: verified.
        val done = PollResult.Done(PollResult.Reason.EXITED, "screen", exitCode = null)
        assertEquals(null, pollCapture(done).exitCode)
        assertEquals(
            me.rerere.rikkahub.data.ai.tools.ToolEffect.UNKNOWN,
            me.rerere.rikkahub.data.ai.tools.exitCodeEffect(pollCapture(done).exitCode),
        )
    }
}
