package me.rerere.rikkahub.service

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Looper
import androidx.work.Data
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.automation.ExternalJobRunner
import me.rerere.rikkahub.data.agentrun.AgentRunKind
import me.rerere.rikkahub.data.agentrun.AgentRunRepository
import me.rerere.rikkahub.data.agentrun.AgentRunStatus
import me.rerere.rikkahub.data.ai.tools.local.triggerJobNowTool
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.db.dao.CronApprovalDao
import me.rerere.rikkahub.data.db.entity.CronApprovalEntity
import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity
import me.rerere.rikkahub.data.db.entity.ScheduledJobRunEntity
import me.rerere.rikkahub.data.preferences.ToolApprovalPreferences
import me.rerere.rikkahub.data.repository.ScheduledJobRepository
import me.rerere.rikkahub.data.repository.ScheduledJobRunRepository
import me.rerere.rikkahub.testsupport.TestWorkManager
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.toolCall
import me.rerere.rikkahub.ui.pages.runs.RunsViewModel
import me.rerere.rikkahub.ui.pages.setting.scheduledjobs.ScheduledJobsViewModel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * A one-time job is switched off by its first run, also when that run stopped to ask him, and a job
 * that keeps failing switches itself off. His Approve and his Retry then started a fire that ended
 * at "the job is off", without a word, and the run stayed "waiting for approval" for good. What he
 * asks for himself now runs and leaves the job off; nobody else can run a job that is off.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CronOwnerAskedRunTest {

    private var rig: ChatEngineRig? = null
    private val ran = CopyOnWriteArrayList<String>()
    private val command = """{"command":"backup.sh"}"""

    @After
    fun tearDown() {
        rig?.let { TestWorkManager.shutdown(it.app) }
        rig?.close()
    }

    private val app: Application get() = RuntimeEnvironment.getApplication()

    private fun rig(): ChatEngineRig = ChatEngineRig(
        listOf(
            Tool(name = "termux_run_command", description = "test tool", execute = { ran += it.toString(); listOf(UIMessagePart.Text("ok")) }),
        ),
    ).also {
        rig = it
        it.drive { it.koin.get<ToolApprovalPreferences>().setYolo(false) }
    }

    private val ChatEngineRig.jobs get() = koin.get<ScheduledJobRepository>()
    private val ChatEngineRig.runs get() = koin.get<ScheduledJobRunRepository>()
    private val ChatEngineRig.scheduler get() = koin.get<CronJobScheduler>()

    private fun ChatEngineRig.insertJob(edit: (ScheduledJobEntity) -> ScheduledJobEntity = { it }) = drive {
        jobs.upsert(
            edit(
                ScheduledJobEntity(
                    id = "job1",
                    name = "Backup",
                    prompt = "Run the backup",
                    assistantId = settings.settingsFlow.value.getCurrentAssistant().id.toString(),
                    scheduleType = "cron",
                    cronExpression = "0 9 * * *",
                    enabled = false,
                    createdAtMs = 1L,
                    askPolicy = "ask",
                ),
            ),
        )
    }

    private fun ChatEngineRig.job(): ScheduledJobEntity = drive { jobs.getById("job1") }!!

    private fun ChatEngineRig.history(): List<ScheduledJobRunEntity> = drive { runs.getRecent("job1", 20) }

    private fun ChatEngineRig.fire(input: Data, attempt: Int = 0): ListenableWorker.Result = drive(timeoutMs = 60_000) {
        TestListenableWorkerBuilder<CronJobWorker>(app).setInputData(input).setRunAttemptCount(attempt).build().doWork()
    }

    /** The work his tap started, as WorkManager would hand it to the worker. */
    private fun ChatEngineRig.startedByTap(): Data = awaitValue(what = { "the tap started nothing" }) {
        TestWorkManager.started.firstOrNull { it.getString(CronJobWorker.KEY_JOB_ID) == "job1" }
    }

    private fun tap(receiver: BroadcastReceiver, intent: Intent) {
        app.registerReceiver(receiver, IntentFilter(intent.action), Context.RECEIVER_NOT_EXPORTED)
        app.sendBroadcast(intent.setPackage(app.packageName))
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun ChatEngineRig.approve(approvalId: String) {
        tap(CronApprovalReceiver(), Intent(CronApprovalReceiver.ACTION_APPROVE).putExtra(CronApprovalReceiver.EXTRA_APPROVAL_ID, approvalId))
        awaitValue(what = { "the Approve never landed" }) {
            drive { koin.get<CronApprovalDao>().getById(approvalId) }?.takeIf { it.status == "approved" }
        }
    }

    @Test
    fun `a one-time job that stopped to ask runs once he approves`() {
        val rig = rig()
        rig.insertJob {
            it.copy(scheduleType = "once", cronExpression = null, enabled = true, atUnixMs = System.currentTimeMillis() - 1_000L, nextRunAtMs = System.currentTimeMillis() - 1_000L)
        }
        rig.provider.script(
            MODEL_ID,
            toolCall("call-1", "termux_run_command", command), reply("I need your OK for that."),
            toolCall("call-2", "termux_run_command", command), reply("Backup done."),
        )
        rig.fire(workDataOf(CronJobWorker.KEY_JOB_ID to "job1"))
        val parked = rig.history().single()
        assertEquals("precondition: it stopped to ask", "awaiting_approval", parked.outcome)
        assertFalse("precondition: its one run is used, so it is off", rig.job().enabled)
        assertTrue(ran.isEmpty())
        val approval = rig.drive { rig.koin.get<CronApprovalDao>().parkedBefore(Long.MAX_VALUE) }.single()

        rig.approve(approval.id)
        rig.fire(rig.startedByTap())

        assertEquals("the approved command ran", 1, ran.size)
        val history = rig.history()
        assertEquals("nothing waits any more: $history", listOf("approval_granted", "success"), history.sortedBy { it.startedAtMs }.map { it.outcome })
        assertEquals("in the chat it stopped in", parked.conversationId, history.first { it.outcome == "success" }.conversationId)
        val ledger = rig.drive { rig.koin.get<AgentRunRepository>().getByDomainId(AgentRunKind.Cron, "job1:${parked.scheduledAtMs}") }.single()
        assertEquals(AgentRunStatus.succeeded.name, ledger.status)
        assertFalse("a one-time job stays off", rig.job().enabled)
    }

    /** A run of job1 that stopped to ask, with its approval "a1" still waiting for him. */
    private fun parkedRun(rig: ChatEngineRig) {
        val now = System.currentTimeMillis()
        val chat = rig.newChat()
        rig.drive {
            rig.service.persistLiveState(chat)
            if (rig.repo.getConversationById(chat) == null) rig.repo.insertConversation(rig.service.getConversationFlow(chat).value)
            rig.runs.insert(
                ScheduledJobRunEntity(
                    id = "parked", jobId = "job1", mode = "llm", scheduledAtMs = now - 1_000L, startedAtMs = now - 1_000L, finishedAtMs = now - 500L,
                    outcome = "awaiting_approval", conversationId = chat.toString(), errorMessage = "awaiting approval: termux_run_command",
                ),
            )
            rig.koin.get<CronApprovalDao>().insert(
                CronApprovalEntity(
                    id = "a1", jobId = "job1", conversationId = chat.toString(), toolName = "termux_run_command", argsJson = command,
                    runId = "parked", createdAtMs = now, status = "parked",
                ),
            )
        }
    }

    @Test
    fun `an approved run goes on past the job's end date and its cap of one a day`() {
        val rig = rig()
        rig.insertJob { it.copy(endAtUnixMs = System.currentTimeMillis() - 60_000L, maxRunsPerDay = 1) }
        parkedRun(rig)
        rig.provider.script(MODEL_ID, toolCall("call-1", "termux_run_command", command), reply("Backup done."))

        rig.approve("a1")
        rig.fire(rig.startedByTap())

        assertEquals(1, ran.size)
        assertEquals(listOf("approval_granted", "success"), rig.history().sortedBy { it.startedAtMs }.map { it.outcome })
        assertEquals("approved: termux_run_command", rig.history().first { it.id == "parked" }.errorMessage)
    }

    @Test
    fun `an approval given while another run of the job goes on waits for it instead of being used up`() {
        val rig = rig()
        rig.insertJob { it.copy(enabled = true) }
        parkedRun(rig)
        rig.approve("a1")
        val resume = rig.startedByTap()

        // The job's next fire has the job, and goes on for longer than any retry count.
        assertTrue(CronJobRunningTracker.start("job1"))
        try {
            repeat(3) { attempt ->
                assertEquals("it tries again later", ListenableWorker.Result.retry(), rig.fire(resume, attempt * 20))
            }
        } finally {
            CronJobRunningTracker.stop("job1")
        }
        assertEquals("nothing is recorded as skipped, and the run still waits", listOf("awaiting_approval"), rig.history().map { it.outcome })

        rig.provider.script(MODEL_ID, toolCall("call-1", "termux_run_command", command), reply("Backup done."))
        assertEquals(ListenableWorker.Result.success(), rig.fire(resume))
        assertEquals(1, ran.size)
        assertEquals(listOf("approval_granted", "success"), rig.history().sortedBy { it.startedAtMs }.map { it.outcome })
    }

    @Test
    fun `the job's last run leaves an approval that waits for it alone, switching it off by hand does not`() {
        val rig = rig()
        rig.insertJob { it.copy(enabled = true, maxRuns = 1, nextRunAtMs = System.currentTimeMillis() - 5_000L) }
        parkedRun(rig)
        rig.approve("a1")
        rig.startedByTap()
        fun approvedRun() = TestWorkManager.infos(app, "cron_job_job1_manual").single().state

        // The fire that was going when he approved ends, and it was the last one the job may have.
        rig.provider.script(MODEL_ID, reply("Nothing to back up."))
        rig.fire(workDataOf(CronJobWorker.KEY_JOB_ID to "job1"))
        assertTrue("precondition: ${rig.history()}", rig.history().any { it.outcome == "success" })
        assertFalse("precondition: the job is off now", rig.job().enabled)
        assertEquals("what he approved still runs", WorkInfo.State.RUNNING, approvedRun())

        rig.drive { rig.scheduler.setEnabled("job1", false) }
        assertEquals("he switched it off: everything of it goes", WorkInfo.State.CANCELLED, approvedRun())
    }

    @Test
    fun `Retry on a job that paused itself runs it and leaves it paused`() {
        val rig = rig()
        rig.insertJob()
        rig.provider.script(MODEL_ID, reply("Nothing to back up."))

        tap(
            ChatNotificationActionReceiver(),
            Intent(ChatNotificationActionReceiver.ACTION_CRON_RETRY).putExtra(ChatNotificationActionReceiver.EXTRA_JOB_ID, "job1"),
        )
        rig.fire(rig.startedByTap())

        assertEquals(listOf("success"), rig.history().map { it.outcome })
        assertFalse(rig.job().enabled)
    }

    @Test
    fun `Run now on a job that is off runs it, from the job's page and from the run list`() {
        val rig = rig()
        rig.insertJob()
        rig.provider.script(MODEL_ID, reply("Nothing to back up."), reply("Still nothing."))
        // The first tap's work ends at once, so the second tap starts its own.
        TestWorkManager.park = false
        val page = ScheduledJobsViewModel(rig.jobs, rig.runs, rig.scheduler, rig.settings)
        assertEquals(ScheduledJobsViewModel.RunNowOutcome.Fired, rig.drive { page.runNow("job1") })
        rig.fire(rig.startedByTap())
        assertEquals(listOf("success"), rig.history().map { it.outcome })

        TestWorkManager.started.clear()
        val list = RunsViewModel(rig.koin.get(), rig.koin.get(), rig.jobs, rig.scheduler, rig.service, rig.koin.get())
        val row = rig.drive { rig.koin.get<AgentRunRepository>().getRecent() }.first { it.kind == AgentRunKind.Cron.wire }
        val outcomes = CopyOnWriteArrayList<RunsViewModel.RerunOutcome>()
        list.rerunCron(row) { outcomes += it }
        assertEquals(RunsViewModel.RerunOutcome.Fired, rig.awaitValue(what = { "no answer to the tap" }) { outcomes.firstOrNull() })
        rig.fire(rig.startedByTap())

        assertEquals(listOf("success", "success"), rig.history().map { it.outcome })
        assertFalse("it stays off", rig.job().enabled)
    }

    @Test
    fun `a job that is off runs for nobody else`() {
        val rig = rig()
        rig.insertJob()

        // Its own schedule (a fire armed before he switched it off).
        rig.fire(workDataOf(CronJobWorker.KEY_JOB_ID to "job1"))
        // The model.
        val answer = rig.drive { triggerJobNowTool(rig.jobs, rig.scheduler).execute(buildJsonObject { put("id", "job1") }) }
        assertTrue(answer.toString(), answer.toString().contains("job_disabled"))
        // Another app.
        val outside = ExternalJobRunner(rig.jobs, paused = { false }) { rig.scheduler.triggerNow(it) }
        assertEquals("rejected:job_disabled", rig.drive { outside.run("job1") })
        assertTrue(TestWorkManager.started.isEmpty())
        // Either of them, switched off only after they fired it.
        rig.drive { rig.scheduler.triggerNow("job1") }
        rig.fire(rig.startedByTap())

        assertTrue("nothing ran: ${rig.history()}", rig.history().isEmpty())
        assertTrue(rig.provider.requests.isEmpty())
    }

    @Test
    fun `a Retry past the job's end date says it has expired`() {
        val rig = rig()
        rig.insertJob { it.copy(endAtUnixMs = System.currentTimeMillis() - 60_000L) }
        rig.drive { rig.scheduler.triggerNow("job1", ownerAsked = true) }

        rig.fire(rig.startedByTap())

        assertTrue(rig.history().isEmpty())
        val titles = shadowOf(app.getSystemService(NotificationManager::class.java)).allNotifications
            .map { it.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() }
        assertTrue(titles.toString(), app.getString(R.string.cron_notif_expired_title) in titles)
    }
}
