package me.rerere.rikkahub

import android.app.Application
import android.os.Looper
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import me.rerere.rikkahub.data.sync.AutoSnapshotPolicy
import me.rerere.rikkahub.data.sync.AutoSnapshotRunner
import me.rerere.rikkahub.testsupport.TestWorkManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * B9 startup: the chat engine is built off the main thread with only the reply bubble's start on
 * it (S10), the launch sweeps run one after another without a slow one holding the rest (S11), and
 * the auto snapshot waits for the charger, or two days past due goes without it (S11).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AppStartupOrderTest {

    private val app: Application get() = RuntimeEnvironment.getApplication()

    @Test
    fun `the sweeps run one after another and a failing one does not stop the rest`() = runTest {
        val queue = LaunchSweepQueue()
        val order = CopyOnWriteArrayList<String>()
        val failures = CopyOnWriteArrayList<Throwable>()
        val firstMayEnd = CompletableDeferred<Unit>()
        queue.add {
            order += "first started"
            firstMayEnd.await()
            order += "first ended"
        }
        queue.add { throw IllegalStateException("a broken sweep") }
        queue.add { order += "third" }
        queue.start(backgroundScope, onFailure = { _, failure -> failures += failure })
        runCurrent()
        assertEquals("the second waits for the first", listOf("first started"), order)
        firstMayEnd.complete(Unit)
        runCurrent()
        assertEquals(listOf("first started", "first ended", "third"), order)
        assertEquals(listOf("a broken sweep"), failures.map { it.message })
        // Work queued later (a sweep registered after the start) runs too, in turn.
        queue.add { order += "late" }
        runCurrent()
        assertEquals("late", order.last())
    }

    @Test
    fun `a sweep whose child never ends does not hold the next sweep`() = runTest {
        val queue = LaunchSweepQueue()
        val order = CopyOnWriteArrayList<String>()
        // A workflow run the sweep resumes: it goes on for as long as the workflow does.
        queue.add {
            launch { awaitCancellation() }
            order += "resumed a run"
        }
        queue.add { order += "next sweep" }
        queue.start(backgroundScope, onFailure = { _, _ -> })
        runCurrent()
        assertEquals(listOf("resumed a run", "next sweep"), order)
    }

    @Test
    fun `a sweep cut short by its own cancellation is reported and the next one runs`() = runTest {
        val queue = LaunchSweepQueue()
        val order = CopyOnWriteArrayList<String>()
        val failures = CopyOnWriteArrayList<Throwable>()
        // A timeout inside the sweep ends it with a CancellationException of its own.
        queue.add { throw kotlinx.coroutines.CancellationException("cut short") }
        queue.add { order += "next sweep" }
        queue.start(backgroundScope, onFailure = { _, failure -> failures += failure })
        runCurrent()
        assertEquals(listOf("cut short"), failures.map { it.message })
        assertEquals(listOf("next sweep"), order)
    }

    @Test
    fun `a sweep that hangs is left running and the queue moves on after its wait`() = runTest {
        val queue = LaunchSweepQueue(waitMs = 1_000)
        val order = CopyOnWriteArrayList<String>()
        val slow = CopyOnWriteArrayList<String>()
        var hung: Job? = null
        queue.named("a slow rebuild") {
            queue.add {
                hung = currentCoroutineContext()[Job]
                awaitCancellation()
            }
        }
        queue.add { order += "next sweep" }
        queue.start(backgroundScope, onFailure = { _, _ -> }, onSlow = { slow += it })
        runCurrent()
        assertTrue("it waits for the slow one first", order.isEmpty())
        advanceTimeBy(1_001)
        runCurrent()
        assertEquals(listOf("next sweep"), order)
        assertEquals(listOf("a slow rebuild"), slow)
        assertTrue("the slow sweep is not cut off", hung?.isActive == true)
    }

    @Test
    fun `the engine is built off the main thread after the gate, the bubble starts on it`() {
        val io = java.util.concurrent.Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val steps = CopyOnWriteArrayList<String>()
        val gate = CompletableDeferred<Unit>()
        fun onMain() = Looper.myLooper() == Looper.getMainLooper()
        val job = CoroutineScope(io).launch {
            buildOffMainThenStart(
                gate = { gate.await() },
                build = {
                    steps += "built, on main: ${onMain()}"
                    "bubble"
                },
                startOnMain = { built -> steps += "$built started, on main: ${onMain()}" },
                io = io,
                main = Dispatchers.Main,
            )
        }
        try {
            Thread.sleep(50)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue("nothing is built before the restore gate opens", steps.isEmpty())
            gate.complete(Unit)
            val deadline = System.currentTimeMillis() + 5_000
            while (!job.isCompleted && System.currentTimeMillis() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(5)
            }
            assertEquals(listOf("built, on main: false", "bubble started, on main: true"), steps.toList())
        } finally {
            io.close()
        }
    }

    @Test
    fun `a first snapshot's uncharged request counts from its first arming`() {
        TestWorkManager.init(app)
        try {
            AutoSnapshotRunner.scheduleNext(app, enabled = true, lastRunAtEpochMs = 0L, intervalDays = 7)
            val first = TestWorkManager.infos(app, AutoSnapshotRunner.UNCHARGED_WORK_NAME).single()
            // Every launch arms again; the two days must not start over each time.
            AutoSnapshotRunner.scheduleNext(app, enabled = true, lastRunAtEpochMs = 0L, intervalDays = 7)
            val pending = TestWorkManager.infos(app, AutoSnapshotRunner.UNCHARGED_WORK_NAME).filterNot { it.state.isFinished }
            assertEquals(listOf(first.id), pending.map { it.id })
        } finally {
            TestWorkManager.shutdown(app)
        }
    }

    @Test
    fun `the auto snapshot waits for the charger, and goes without it two days late`() {
        val day = 24L * 60 * 60 * 1000
        val now = System.currentTimeMillis()
        assertEquals("a first snapshot: two days from now", AutoSnapshotPolicy.UNCHARGED_AFTER_MS, AutoSnapshotPolicy.unchargedDelayMs(true, 0L, now, 7))
        assertEquals("already three days late: now", 0L, AutoSnapshotPolicy.unchargedDelayMs(true, now - 10 * day, now, 7))
        assertNull(AutoSnapshotPolicy.unchargedDelayMs(false, now, now, 7))
        TestWorkManager.init(app)
        try {
            // Last taken 8 days ago on a 7-day interval: due a day ago.
            AutoSnapshotRunner.scheduleNext(app, enabled = true, lastRunAtEpochMs = now - 8 * day, intervalDays = 7)
            val charging = TestWorkManager.infos(app, AutoSnapshotRunner.WORK_NAME).single()
            assertTrue(charging.constraints.requiresCharging())
            assertFalse("charging only, not idle", charging.constraints.requiresDeviceIdle())
            // TestWorkManager runs work whose delay and constraints are met at once: due now and still
            // waiting means it waits for the charger.
            assertFalse(charging.state.isFinished)
            val uncharged = TestWorkManager.infos(app, AutoSnapshotRunner.UNCHARGED_WORK_NAME).single()
            assertFalse(uncharged.constraints.requiresCharging())
            assertTrue("48 h past due: one more day", uncharged.initialDelayMillis in (day - 60_000)..day)
            // Switched off: both go.
            AutoSnapshotRunner.scheduleNext(app, enabled = false, lastRunAtEpochMs = now, intervalDays = 7)
            assertTrue(TestWorkManager.infos(app, AutoSnapshotRunner.WORK_NAME).all { it.state.isFinished })
            assertTrue(TestWorkManager.infos(app, AutoSnapshotRunner.UNCHARGED_WORK_NAME).all { it.state.isFinished })
        } finally {
            TestWorkManager.shutdown(app)
        }
    }
}
