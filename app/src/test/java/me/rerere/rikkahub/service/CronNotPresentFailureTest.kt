package me.rerere.rikkahub.service

import android.app.Application
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.uuid.Uuid
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.automation.ExternalRunEnd
import me.rerere.rikkahub.automation.externalRunEnd
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import me.rerere.rikkahub.data.preferences.ToolApprovalPreferences
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.toolCall
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Group E fix round 2, N1: an ask-policy job with no pin whose run reads SMS. Since round 1 the
 * read is refused as not present instead of parking for an Approve notification; the run must not
 * then record a quiet "Success". It fails, and its error names the read and the pin it needs.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CronNotPresentFailureTest {

    private var rig: ChatEngineRig? = null
    private val ran = CopyOnWriteArrayList<String>()
    private val marked = mutableListOf<Uuid>()

    @After
    fun tearDown() {
        marked.forEach(HeadlessConversations::unmark)
        rig?.close()
    }

    @Test
    fun askJobReadingSmsWithoutPinFails() {
        val rig = ChatEngineRig(
            listOf(Tool(name = "list_sms_inbox", description = "test tool", execute = { ran += "list_sms_inbox"; listOf(UIMessagePart.Text("""{"messages":[]}""")) })),
        ).also { rig = it }
        rig.drive { rig.koin.get<ToolApprovalPreferences>().setYolo(false) }
        // The job's run, as CronJobWorker.runLlm marks it: unattended, ask policy, no pins.
        val id = rig.newChat().also(marked::add)
        HeadlessConversations.mark(id)
        rig.provider.script(MODEL_ID, toolCall("call-1", "list_sms_inbox", "{}"), reply("I couldn't read the SMS."))
        rig.send(id, "Summarise today's SMS")
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.lastOrNull()?.toText()?.contains("couldn't") == true }
        rig.awaitIdle(id, timeoutMs = 10_000)
        val run = rig.service.getConversationFlow(id).value

        assertNull("nothing parks", blockedToolFromConversation(run))
        val refused = notPresentToolFromConversation(run)
        assertEquals("list_sms_inbox", refused)
        val (outcome, error) = cronRunEnd("success", null, parkedTool = null, refusedRead = refused)
        assertEquals("failed", outcome)
        assertEquals("not_present: list_sms_inbox: a job reads this only with a read pin (job page › Allowed while you're away)", error)
        assertTrue(ran.isEmpty())
        // A RUN_TASK / RUN_JOB caller is told the run was blocked.
        assertEquals(ExternalRunEnd.BLOCKED, externalRunEnd(run.currentMessages).first)
    }

    /**
     * Fix round 3, N5: a run that refuses a read and parks a command. The parked row keeps the
     * refusal; once he approves the command, the resumed run (whose window starts after the
     * "[Approval granted]" message) still ends failed and names the read.
     */
    @Test
    fun parkedRunStillReportsRefusedReadAfterResume() {
        val rig = ChatEngineRig(
            listOf(
                Tool(name = "list_sms_inbox", description = "test tool", execute = { ran += "list_sms_inbox"; listOf(UIMessagePart.Text("""{"messages":[]}""")) }),
                Tool(name = "termux_run_command", description = "test tool", execute = { ran += "termux_run_command"; listOf(UIMessagePart.Text("ok")) }),
            ),
        ).also { rig = it }
        rig.drive { rig.koin.get<ToolApprovalPreferences>().setYolo(false) }
        val id = rig.newChat().also(marked::add)
        HeadlessConversations.mark(id)
        val command = """{"command":"backup.sh"}"""
        rig.provider.script(
            MODEL_ID,
            toolCall("call-1", "list_sms_inbox", "{}"),
            toolCall("call-2", "termux_run_command", command),
            reply("Waiting for approval."),
        )
        rig.send(id, "Read my SMS and run backup.sh")
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.lastOrNull()?.toText()?.contains("Waiting") == true }
        rig.awaitIdle(id, timeoutMs = 10_000)
        val parkedRun = rig.service.getConversationFlow(id).value
        val parked = blockedToolFromConversation(parkedRun)
        assertEquals("termux_run_command", parked?.toolName)
        val (parkedOutcome, parkedError) = cronRunEnd("success", null, parked?.toolName, runRefusedRead(parkedRun, carriedError = null))
        assertEquals("awaiting_approval", parkedOutcome)
        assertEquals("awaiting approval: termux_run_command; $SMS_REFUSAL", parkedError)

        // He approves the command: the resumed run runs it and answers.
        HeadlessConversations.grantTool(id, "termux_run_command", command)
        rig.provider.script(MODEL_ID, toolCall("call-3", "termux_run_command", command), reply("Backup done."))
        rig.send(id, "[Approval granted] The user approved the `termux_run_command` tool. Continue the task.")
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.lastOrNull()?.toText()?.contains("Backup done") == true }
        rig.awaitIdle(id, timeoutMs = 10_000)
        val resumed = rig.service.getConversationFlow(id).value
        assertNull("the approved command does not park again", blockedToolFromConversation(resumed))
        assertNull("the read is before the resumed run's window", notPresentToolFromConversation(resumed))
        val (outcome, error) = cronRunEnd("success", null, parkedTool = null, refusedRead = runRefusedRead(resumed, carriedError = parkedError))
        assertEquals("failed", outcome)
        assertEquals(SMS_REFUSAL, error)
        assertEquals(listOf("termux_run_command"), ran.toList())
    }

    @Test
    fun timedOutRunKeepsItsOutcome() {
        val (outcome, error) = cronRunEnd("timed_out", "llm turn exceeded 10min", parkedTool = null, refusedRead = "list_sms_inbox")
        assertEquals("timed_out", outcome)
        assertEquals("llm turn exceeded 10min; $SMS_REFUSAL", error)
        // A run that failed on its own keeps its error first, then the read.
        assertEquals("failed" to "provider_error; $SMS_REFUSAL", cronRunEnd("failed", "provider_error", null, "list_sms_inbox"))
    }

    private companion object {
        const val SMS_REFUSAL = "not_present: list_sms_inbox: a job reads this only with a read pin (job page › Allowed while you're away)"
    }
}
