package me.rerere.rikkahub.data.ai.tools

import me.rerere.rikkahub.service.chat.shellGrantsEndWithTurn
import me.rerere.rikkahub.testsupport.SourcePin
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * A shell grant covers one task: it used to last until the app restarted, so one tap let every
 * later Termux command in the chat run unseen, including ones steered hours later by a web page.
 */
class ToolApprovalAllowListTest {

    private var now = 1_000_000L
    private val chat = Uuid.random()
    private val other = Uuid.random()

    @Before
    fun setUp() {
        ToolApprovalAllowList.clock = { now }
    }

    @After
    fun tearDown() {
        ToolApprovalAllowList.clearChat(chat)
        ToolApprovalAllowList.clearChat(other)
        ToolApprovalAllowList.clock = System::currentTimeMillis
    }

    @Test
    fun `a shell grant ends with the task`() {
        ToolApprovalAllowList.grantForChat(chat, "termux_run_command")
        assertTrue(ToolApprovalAllowList.isAllowedForChat(chat, "termux_run_command"))

        ToolApprovalAllowList.endTurn(chat)

        assertFalse(ToolApprovalAllowList.isAllowedForChat(chat, "termux_run_command"))
    }

    @Test
    fun `a shell grant runs out after fifteen idle minutes`() {
        ToolApprovalAllowList.grantForChat(chat, "termux_run_command")
        now += ToolApprovalAllowList.SHELL_GRANT_IDLE_MS

        assertFalse(ToolApprovalAllowList.isAllowedForChat(chat, "termux_run_command"))
        assertFalse(ToolApprovalAllowList.hasLiveShellGrant(chat))
    }

    @Test
    fun `using a shell grant keeps it alive`() {
        ToolApprovalAllowList.grantForChat(chat, "termux_run_command")
        now += ToolApprovalAllowList.SHELL_GRANT_IDLE_MS - 1
        assertTrue(ToolApprovalAllowList.isAllowedForChat(chat, "termux_run_command"))
        now += ToolApprovalAllowList.SHELL_GRANT_IDLE_MS - 1
        assertTrue(ToolApprovalAllowList.isAllowedForChat(chat, "termux_run_command"))
    }

    @Test
    fun `other tools keep their chat-long grant past the end of a task`() {
        ToolApprovalAllowList.grantForChat(chat, "web_fetch")
        ToolApprovalAllowList.grantForChat(chat, "termux_run_command")
        now += ToolApprovalAllowList.SHELL_GRANT_IDLE_MS * 10

        ToolApprovalAllowList.endTurn(chat)

        assertTrue(ToolApprovalAllowList.isAllowedForChat(chat, "web_fetch"))
        assertFalse(ToolApprovalAllowList.isAllowedForChat(chat, "termux_run_command"))
    }

    @Test
    fun `ending one chat's task leaves another chat's grant`() {
        ToolApprovalAllowList.grantForChat(chat, "termux_run_command")
        ToolApprovalAllowList.grantForChat(other, "termux_run_command")

        ToolApprovalAllowList.endTurn(chat)

        assertTrue(ToolApprovalAllowList.hasLiveShellGrant(other))
        assertFalse(ToolApprovalAllowList.hasLiveShellGrant(chat))
    }

    @Test
    fun `revoke drops the live shell grant`() {
        ToolApprovalAllowList.grantForChat(chat, "termux_write_file")
        assertTrue(ToolApprovalAllowList.hasLiveShellGrant(chat))

        ToolApprovalAllowList.revokeShellGrants(chat)

        assertFalse(ToolApprovalAllowList.isAllowedForChat(chat, "termux_write_file"))
    }

    @Test
    fun `a long task's shell grant lasts across its rounds`() {
        // Each round of a long task ended the turn, so "Allow for this task" asked again at the
        // start of every round.
        ToolApprovalAllowList.grantForChat(chat, "termux_run_command")
        if (shellGrantsEndWithTurn(waitsForAnswer = false, inLongTask = true)) ToolApprovalAllowList.endTurn(chat)
        assertTrue(ToolApprovalAllowList.isAllowedForChat(chat, "termux_run_command"))

        assertTrue("an ordinary turn that is done ends it", shellGrantsEndWithTurn(waitsForAnswer = false, inLongTask = false))
        assertFalse("a turn waiting on him keeps it", shellGrantsEndWithTurn(waitsForAnswer = true, inLongTask = false))
        assertFalse(shellGrantsEndWithTurn(waitsForAnswer = true, inLongTask = true))
    }

    @Test
    fun `the grant ends when the long task does`() {
        // The rounds run inside ChatService's turn job, which a JVM test cannot drive; the rule is
        // tested above and its three call sites are pinned here.
        val service = SourcePin.stripComments(SourcePin.text("app/src/main/java/me/rerere/rikkahub/service/ChatService.kt"))
        assertTrue(
            "a round's end keeps the grant while the task goes on",
            SourcePin.contains(service, "shellGrantsEndWithTurn(waitsForAnswer, inLongTask = conversationId in _longTasks.value)"),
        )
        val endLongTask = service.substringAfter("fun endLongTask(conversationId: Uuid) {").substringBefore("\n    }")
        assertTrue("ending the task ends the grant", endLongTask.contains("ToolApprovalAllowList.endTurn(conversationId)"))
        val idle = service.substringAfter("LongTaskStep.IDLE ->").substringBefore("LongTaskStep.OUT_OF_TIME")
        assertTrue("a task that stops on its own ends the grant", idle.contains("ToolApprovalAllowList.endTurn(conversationId)"))
        // A round that throws used to leave long-task mode, and so the grant, on.
        val failure = service.substringAfter("internal fun endLongTaskOnFailure(conversationId: Uuid) {").substringBefore("\n    }")
        assertTrue("a failed round ends the task", failure.contains("endLongTask(conversationId)"))
        assertTrue(
            "the send and continue paths end the task when a round throws",
            Regex("""if \(e is CancellationException\) throw e\s+endLongTaskOnFailure\(conversationId\)""").findAll(service).count() >= 2,
        )
        val approvals = SourcePin.stripComments(SourcePin.text("app/src/main/java/me/rerere/rikkahub/service/chat/ChatApprovalController.kt"))
        assertTrue(
            "the approval resume path does the same",
            Regex("""if \(e is CancellationException\) throw e\s+service\.endLongTaskOnFailure\(conversationId\)""").containsMatchIn(approvals),
        )
    }
}
