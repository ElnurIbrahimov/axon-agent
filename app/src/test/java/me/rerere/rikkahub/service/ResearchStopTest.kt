package me.rerere.rikkahub.service

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import androidx.room.Room
import androidx.work.testing.WorkManagerTestInitHelper
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID
import me.rerere.rikkahub.data.ai.research.ResearchCheckpoint
import me.rerere.rikkahub.data.ai.research.ResearchCheckpointStore
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.ResearchRunEntity
import me.rerere.rikkahub.utils.sendNotification
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Stop on a paused background run (its work waits for WorkManager to run it again) only cancelled
 * work that would never run: the row stayed "running, paused" for a week, the card kept a dead
 * Stop, and the checkpoint and the paused notification stayed behind.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ResearchStopTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun run(id: String, stage: String) = ResearchRunEntity(
        id = id,
        question = "q",
        status = ResearchRunEntity.STATUS_RUNNING,
        stage = stage,
        createdAt = 1L,
        updatedAt = 1L,
    )

    private val checkpoint = ResearchCheckpoint(
        areas = emptyList(),
        roundsDone = 1,
        followUps = 0,
        searchDone = false,
        tried = emptyList(),
        pagesFound = 3,
        emptySearches = 0,
        maxReads = 80,
        spentMs = 60_000L,
        sources = emptyList(),
        facts = emptyList(),
    )

    @Test
    fun `stopping a paused run closes its row and drops its checkpoint`() = runBlocking {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val dao = db.researchRunDao()
        val checkpoints = ResearchCheckpointStore(db.researchCheckpointDao())
        dao.insert(run("paused", "paused"))
        dao.insert(run("working", "reading"))
        for (id in listOf("paused", "working")) {
            checkpoints.sinkFor(id).save(checkpoint)
            ResearchNotes.append(context, id, "focus on Europe")
        }
        context.sendNotification(CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID, ResearchWork.notificationId("paused")) { title = "paused" }

        ResearchWork.stop(context, dao, checkpoints, "paused")
        ResearchWork.stop(context, dao, checkpoints, "working")

        val closed = dao.getById("paused")!!
        assertEquals(ResearchRunEntity.STATUS_FAILED, closed.status)
        assertEquals("stopped", closed.error)
        assertNull(checkpoints.load("paused"))
        assertNull(ResearchNotes.get(context, "paused"))
        val shown = shadowOf(context.getSystemService(NotificationManager::class.java)).allNotifications
        assertEquals("the paused notification goes", 0, shown.size)

        // A run still working closes its own row when its worker sees the stop.
        assertEquals(ResearchRunEntity.STATUS_RUNNING, dao.getById("working")!!.status)
        assertNotNull(checkpoints.load("working"))
    }

    @Test
    fun `a run waiting on its crash retry reads as paused and Stop closes it`() = runBlocking {
        // The failed attempt left the row "failed" while the retry waited: the card had no Stop, and
        // 30-90 s later the run came back.
        val dao = db.researchRunDao()
        val checkpoints = ResearchCheckpointStore(db.researchCheckpointDao())
        dao.insert(run("crashed", "writing").copy(status = ResearchRunEntity.STATUS_FAILED, error = "IllegalStateException: boom"))
        checkpoints.sinkFor("crashed").save(checkpoint)

        ResearchWork.markPaused(dao, "crashed")

        val waiting = dao.getById("crashed")!!
        assertEquals(ResearchRunEntity.STATUS_RUNNING, waiting.status)
        assertEquals(ResearchWork.PAUSED_STAGE, waiting.stage)

        ResearchWork.stop(context, dao, checkpoints, "crashed")
        assertEquals(ResearchRunEntity.STATUS_FAILED, dao.getById("crashed")!!.status)
        assertEquals("stopped", dao.getById("crashed")!!.error)
        assertNull(checkpoints.load("crashed"))
    }
}
