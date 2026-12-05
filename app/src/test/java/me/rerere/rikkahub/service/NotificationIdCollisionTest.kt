package me.rerere.rikkahub.service

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import androidx.core.app.NotificationCompat
import me.rerere.rikkahub.testsupport.TestWorkManager
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The journal reminder and the safe-backup notice shared notification id 742_001, so every
 * successful backup and turning safe backup off removed the "pages are due" reminder.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class NotificationIdCollisionTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private val manager get() = context.getSystemService(NotificationManager::class.java)

    @Before
    fun setUp() {
        TestWorkManager.init(context)
    }

    @After
    fun tearDown() {
        TestWorkManager.shutdown(context)
    }

    @Test
    fun `turning safe backup off leaves the journal reminder`() {
        manager.createNotificationChannel(NotificationChannel("memory_journal", "Journal", NotificationManager.IMPORTANCE_DEFAULT))
        manager.notify(
            MemoryDreamWorker.NOTIFICATION_ID,
            NotificationCompat.Builder(context, "memory_journal")
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle("2 journal pages are due")
                .build(),
        )

        SafeBackupWorker.cancel(context)

        assertTrue(
            "the journal reminder is still showing",
            manager.activeNotifications.any { it.id == MemoryDreamWorker.NOTIFICATION_ID },
        )
    }
}
