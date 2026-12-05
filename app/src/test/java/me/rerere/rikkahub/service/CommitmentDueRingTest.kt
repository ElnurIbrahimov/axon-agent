package me.rerere.rikkahub.service

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.commitments.CommitmentStatus
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.CommitmentEntity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Fix round 1: a dated to-do's own ring. Each ring is its own notification (I3), and the ring
 * keeps the hourly pass's gates and stamp (m6).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CommitmentDueRingTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var db: AppDatabase
    private val now = System.currentTimeMillis()

    private val notifications get() = shadowOf(context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).allNotifications

    @Before
    fun setUp() {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun row(id: String, text: String, due: Long = now): CommitmentEntity = runBlocking {
        CommitmentEntity(id = id, text = text, status = CommitmentStatus.OPEN, dueAt = due, createdAt = 0, updatedAt = 0)
            .also { db.commitmentDao().upsert(it) }
    }

    private fun ring(id: String, settings: Settings = Settings()) = runBlocking {
        ringCommitmentDue(context, db.commitmentDao(), settings, id, now)
    }

    @Test
    fun twoRingsAreTwoNotifications() {
        // "Call the bank" at 18:00 and "Send the report" at 18:15: the second ring used to replace
        // the first, which was already stamped, so "Call the bank" was gone.
        row("bank", "Call the bank")
        row("report", "Send the report")
        ring("bank")
        ring("report")
        assertEquals(2, notifications.size)
    }

    @Test
    fun theRingKeepsTheHourlyPassGatesAndStampsTheRow() = runBlocking {
        // m6: nudges off and automations paused keep it quiet; a post stamps the row.
        row("rent", "Pay the rent")
        ring("rent", Settings().copy(commitmentNudgesEnabled = false))
        ring("rent", Settings().copy(automationsPausedUntilMs = now + 60 * 60_000L))
        assertEquals("quiet while off or paused", 0, notifications.size)
        assertEquals("not stamped while quiet", null, db.commitmentDao().get("rent")!!.nudgedAt)

        ring("rent")
        assertEquals(1, notifications.size)
        assertEquals("stamped once posted", now, db.commitmentDao().get("rent")!!.nudgedAt)

        // A row done meanwhile, or one given a later time, does not ring.
        row("later", "Book the flight", due = now + 3 * 60 * 60_000L)
        ring("later")
        assertEquals(1, notifications.size)
    }
}
