package me.rerere.rikkahub.data.ai.exec

import me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults
import me.rerere.rikkahub.data.files.CredentialPaths
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The job ledger records commands and their full output, so it follows the same privacy rules as
 * the conversation that ran them.
 *
 * It listed every conversation's commands by default, needed no approval, was readable by
 * unattended runs (termux_session_read, which reads the same logs, is forbidden there), recorded
 * incognito commands, and its folder was served by the web companion's file route.
 */
class ExecJobPrivacyTest {

    private fun job(conversationId: String?) = ExecJob(
        id = "j1",
        surface = ExecSurface.TERMUX_ONESHOT,
        conversationId = conversationId,
        command = "ls",
        startedAtMs = 1L,
    )

    @Test
    fun `a job is visible to the conversation that started it`() {
        assertTrue(job("chat-a").visibleTo("chat-a"))
    }

    @Test
    fun `a job is hidden from every other conversation`() {
        assertFalse(job("chat-a").visibleTo("chat-b"))
        assertFalse(job("chat-a").visibleTo(null))
    }

    @Test
    fun `a job recorded without a conversation belongs to none`() {
        // Records from before jobs carried a conversation may come from an incognito chat.
        assertFalse(job(null).visibleTo("chat-a"))
    }

    @Test
    fun `no unattended run may list or read the ledger`() {
        assertFalse(ToolApprovalDefaults.allowedUnattended("exec_jobs_list"))
        assertFalse(ToolApprovalDefaults.allowedUnattended("exec_job_read"))
    }

    @Test
    fun `the web companion never serves the ledger`() {
        assertTrue(CredentialPaths.isDeniedRelativePath("exec/jobs.json"))
        assertTrue(CredentialPaths.isDeniedRelativePath("exec/1234.log"))
    }
}
