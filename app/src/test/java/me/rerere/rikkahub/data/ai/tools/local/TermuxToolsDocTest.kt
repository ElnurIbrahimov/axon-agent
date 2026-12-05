package me.rerere.rikkahub.data.ai.tools.local

import android.app.Application
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * What the model reads about Termux (the bundled agent-core TOOLS.md). It covered 3 of the Termux
 * tools, told the model never to use F-Droid, to bind servers to 0.0.0.0, and never said a call
 * is a fresh shell or which `~` each tool family means.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TermuxToolsDocTest {

    private val doc: String by lazy {
        RuntimeEnvironment.getApplication().assets.open("default-skills/agent-core/TOOLS.md")
            .bufferedReader().readText()
    }

    @Test
    fun `every Termux tool is named`() {
        listOf(
            "termux_run_command", "termux_session_start", "termux_session_send", "termux_session_read",
            "termux_read_file", "termux_write_file", "termux_edit_file",
            "exec_jobs_list", "exec_job_read", "exec_job_stop",
        ).forEach { assertTrue(it, doc.contains(it)) }
    }

    @Test
    fun `the facts the model got wrong are right`() {
        assertTrue(doc.contains("F-Droid or GitHub"))
        assertTrue(doc.contains("one terminal"))
        assertTrue(doc.contains("stdin is closed"))
        assertTrue(doc.contains("Termux's home"))
        assertTrue(doc.contains("127.0.0.1"))
        assertFalse(doc.contains("Do NOT recommend the Play Store or F-Droid"))
        assertFalse(doc.contains("bind it to `0.0.0.0`"))
        assertFalse(doc.contains("force-stop Termux"))
    }
}
