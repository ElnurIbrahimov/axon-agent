package me.rerere.rikkahub.workflow.trigger

import android.app.Application
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.bootRestoreGate
import me.rerere.rikkahub.service.cronFireGate
import me.rerere.rikkahub.testsupport.TestWorkManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * A workflow's exact alarm checked "not running" and then replaced the request with no lock
 * between, so a fire WorkManager started in that moment was replaced (stopped) partway through a
 * recorded-UI step sequence. The alarm now takes the cron fire gate, and the worker waits at it
 * before its first step, as the scheduled jobs do.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WorkflowAlarmFireGateTest {

    private val context get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        bootRestoreGate.complete(Unit)
        TestWorkManager.init(context)
    }

    @After
    fun tearDown() {
        TestWorkManager.shutdown(context)
    }

    @Test
    fun `a fire started while the alarm decides waits at the gate and is stopped before its first step`() = runBlocking {
        val worker = TestListenableWorkerBuilder<WorkflowTimeCronWorker>(context)
            .setInputData(workDataOf(TimeCronTriggerFamily.KEY_WORKFLOW_ID to "wf1"))
            .build()
        var result: ListenableWorker.Result? = null
        cronFireGate.lock()
        try {
            val fire = launch(start = CoroutineStart.UNDISPATCHED) { result = worker.doWork() }
            assertTrue("the fire waits at the gate", fire.isActive)
            // The alarm's replace stops it.
            fire.cancelAndJoin()
        } finally {
            cronFireGate.unlock()
        }
        assertEquals("it never got as far as the workflow", null, result)
    }

    @Test
    fun `the alarm waits for the gate before it checks and replaces`() = runBlocking {
        cronFireGate.lock()
        val alarm = launch(start = CoroutineStart.UNDISPATCHED) { TimeCronTriggerFamily.fireNow(context, "wf1") }
        try {
            // Time enough for an alarm that ignored the gate to read, replace and finish.
            kotlinx.coroutines.delay(500)
            assertTrue("the alarm holds off while another check-and-replace runs", alarm.isActive)
            assertTrue("nothing enqueued yet", TestWorkManager.infos(context, TimeCronTriggerFamily.workName("wf1")).isEmpty())
        } finally {
            cronFireGate.unlock()
        }
        alarm.join()
        val armed = TestWorkManager.infos(context, TimeCronTriggerFamily.workName("wf1"))
        assertEquals("then it arms the immediate fire", 1, armed.size)
        assertFalse(armed.single().state.isFinished)
        assertFalse("the gate is open again", cronFireGate.isLocked)
    }

    @Test
    fun `a fire that is already running is left alone`() = runBlocking {
        TimeCronTriggerFamily.fireNow(context, "wf1")
        val name = TimeCronTriggerFamily.workName("wf1")
        if (TestWorkManager.infos(context, name).any { it.state == WorkInfo.State.ENQUEUED }) TestWorkManager.runPending(context, name)
        val running = TestWorkManager.infos(context, TimeCronTriggerFamily.workName("wf1")).map { it.id to it.state }
        assertEquals(WorkInfo.State.RUNNING, running.single().second)

        TimeCronTriggerFamily.fireNow(context, "wf1")
        assertEquals(running, TestWorkManager.infos(context, TimeCronTriggerFamily.workName("wf1")).map { it.id to it.state })
    }
}
