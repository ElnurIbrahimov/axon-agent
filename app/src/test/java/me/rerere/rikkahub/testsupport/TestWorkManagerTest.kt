package me.rerere.rikkahub.testsupport

import android.app.Application
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import me.rerere.rikkahub.service.CronJobWorker
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

/**
 * The tests that keep a fire running across an edit, a re-arm or a cold sync rely on a parked
 * stand-in staying RUNNING until WorkManager stops it, whenever the garbage collector runs.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TestWorkManagerTest {

    private val context get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        TestWorkManager.init(context)
    }

    @After
    fun tearDown() {
        TestWorkManager.shutdown(context)
    }

    private fun states() = TestWorkManager.infos(context, "parked").map { it.id to it.state }

    @Test
    fun `a parked stand-in is still running after a garbage collection`() {
        val request = OneTimeWorkRequestBuilder<CronJobWorker>().setInitialDelay(1, TimeUnit.HOURS).build()
        WorkManager.getInstance(context).enqueueUniqueWork("parked", ExistingWorkPolicy.REPLACE, request).result.get()
        TestWorkManager.runPending(context, "parked")
        val running = states()
        assertEquals(WorkInfo.State.RUNNING, running.single().second)

        repeat(3) {
            System.gc()
            System.runFinalization()
            Thread.sleep(50)
        }

        assertEquals(running, states())
    }
}
