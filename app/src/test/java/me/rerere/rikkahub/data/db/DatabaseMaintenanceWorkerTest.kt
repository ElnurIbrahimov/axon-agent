package me.rerere.rikkahub.data.db

import android.app.Application
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * VACUUM (a rewrite of the whole database) and the memory upkeep (scans that grow with the
 * square of the pool) ran a few seconds after every app start. They now wait for the phone to
 * be charging and idle.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DatabaseMaintenanceWorkerTest {

    @Test
    fun `the heavy pass waits for charging and idle`() {
        val constraints = DatabaseMaintenanceWorker.request().workSpec.constraints
        assertTrue(constraints.requiresCharging())
        assertTrue(constraints.requiresDeviceIdle())
    }
}
