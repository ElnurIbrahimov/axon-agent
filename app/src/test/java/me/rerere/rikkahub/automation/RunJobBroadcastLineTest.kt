package me.rerere.rikkahub.automation

import me.rerere.rikkahub.data.ai.tools.ShellRisk
import me.rerere.rikkahub.data.ai.tools.local.TermuxFiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * C2: external_automation_status names the Termux line that fires one of his jobs (RUN_JOB), so a
 * bundled skill can teach it without the package or class names in its text. The token is read
 * from a file he writes himself, never from the command.
 */
class RunJobBroadcastLineTest {

    @Test
    fun `the line fires RUN_JOB on this build's receiver with the token read from his file`() {
        assertEquals(
            "am broadcast --user 0 -n excp.rikkahub/me.rerere.rikkahub.automation.ExternalAutomationReceiver " +
                "-a me.rerere.rikkahub.RUN_JOB --es job_id <JOB_ID> --es token \"\$(cat ~/.config/axon/token.key)\"",
            runJobBroadcastLine("excp.rikkahub"),
        )
    }

    @Test
    fun `the token file is one the agent can't read and a command naming it is flagged`() {
        assertTrue(TermuxFiles.isCredentialPath(TermuxFiles.resolve(RUN_JOB_TOKEN_FILE)))
        assertTrue(ShellRisk.Flag.CREDENTIAL_PATH in ShellRisk.commandFlags(runJobBroadcastLine("excp.rikkahub")))
    }
}
