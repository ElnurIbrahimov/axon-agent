package me.rerere.rikkahub.data.ai.tools.local

import android.app.Application
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.ai.exec.ExecJob
import me.rerere.rikkahub.data.ai.exec.ExecJobStore
import me.rerere.rikkahub.data.ai.exec.ExecJobs
import me.rerere.rikkahub.data.ai.exec.ExecSurface
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * exec_job_read needs no approval, yet it read the same Termux session transcript (sudo and ssh
 * password prompts included) that termux_session_read asks before reading. A session job now
 * points the model at the tool that asks.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ExecJobReadSurfaceTest {

    @Test
    fun `a session transcript is not readable through the job ledger`() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val store = ExecJobStore(app).also { ExecJobs.init(it) }
        store.record(
            ExecJob(
                id = "job-1",
                surface = ExecSurface.TERMUX_SESSION,
                conversationId = "c1",
                command = "ssh prod",
                startedAtMs = 1L,
                handle = "s1",
                remoteLogPath = "/data/data/com.termux/files/home/.rk/s1.log",
            ),
        )

        val reply = execJobReadTool(app, ToolInvocationContext(callerConversationId = "c1"))
            .execute(Json.parseToJsonElement("""{"job_id":"job-1"}"""))
            .joinToString { it.toString() }

        assertTrue(reply, reply.contains("session_transcript"))
        assertTrue(reply, reply.contains("termux_session_read"))
    }
}
