package me.rerere.rikkahub.ui.pages.extensions.workspace

import me.rerere.workspace.BackgroundStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * C3: "Set up Python" on the workspace page installs Python with pandas, openpyxl and matplotlib
 * in the background, shows its progress and can be cancelled. Only his tap starts it.
 */
class WorkspacePythonSetupTest {

    private fun status(running: Boolean, exit: Int?, out: String = "", err: String = "") = BackgroundStatus(
        id = "bg1",
        command = PYTHON_SETUP_COMMAND,
        cwd = "",
        running = running,
        exitCode = exit,
        startedAtMillis = 0L,
        stdout = out,
        stderr = err,
        droppedStdout = 0L,
        droppedStderr = 0L,
    )

    @Test
    fun `it installs Ubuntu's own packages and checks they import`() {
        listOf("apt-get update", "apt-get install -y", "python3-pandas", "python3-openpyxl", "python3-matplotlib", "import pandas, openpyxl, matplotlib")
            .forEach { assertTrue(it, it in PYTHON_SETUP_COMMAND) }
        // Ubuntu 24.04 refuses a system-wide pip install (PEP 668).
        assertFalse("pip" in PYTHON_SETUP_COMMAND.replace("python3-pip", ""))
    }

    @Test
    fun `its progress is the last line it printed, then done or why it stopped`() {
        assertEquals(
            PythonSetup.Running("bg1", "Unpacking python3-pandas (2.1.4) ..."),
            pythonSetupOf(status(running = true, exit = null, out = "Reading package lists...\nUnpacking python3-pandas (2.1.4) ...\n")),
        )
        assertEquals(PythonSetup.Done, pythonSetupOf(status(running = false, exit = 0, out = "Python is ready\n")))
        assertEquals(
            PythonSetup.Failed(100, "E: Unable to locate package python3-openpyxl"),
            pythonSetupOf(status(running = false, exit = 100, out = "Reading package lists...\n", err = "E: Unable to locate package python3-openpyxl\n")),
        )
    }
}
