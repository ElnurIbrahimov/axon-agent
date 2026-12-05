package me.rerere.rikkahub.service

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity
import me.rerere.rikkahub.data.db.entity.ScheduledJobRunEntity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.UUID

/**
 * Boot catch-up starts after the last run or the last deliberate skip (quiet hours, a pause, a
 * cap, a catch-up skip, a collision with a running twin): those write a row without moving
 * lastRunAtMs. Only those: a run cut off by a reboot (cancelled, process_killed_replay) may fire
 * again, and a manual run is no scheduled window, so neither may hide a window still owed.
 * Real in-memory Room, because the choice lives in the SQL.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CatchupSkippedSlotTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private val z = ZoneId.of("UTC")
    private fun ms(h: Int, m: Int = 0) = LocalDateTime.of(2026, 6, 1, h, m).atZone(z).toInstant().toEpochMilli()

    private val job = ScheduledJobEntity(
        id = "j", name = "n", prompt = "p", assistantId = "a",
        scheduleType = "cron", cronExpression = "0 * * * *", timezone = "UTC",
        catchup = "fire_all", createdAtMs = 0L,
    )

    private fun row(outcome: String, slotMs: Long, startedAtMs: Long = slotMs) = ScheduledJobRunEntity(
        id = UUID.randomUUID().toString(),
        jobId = job.id,
        mode = "llm",
        scheduledAtMs = slotMs,
        startedAtMs = startedAtMs,
        finishedAtMs = startedAtMs,
        outcome = outcome,
        conversationId = null,
        errorMessage = null,
    )

    /** What the boot receiver plans at 13:00 after a last real run at 08:00. */
    private fun replayed(): List<Long> = runBlocking {
        val skipped = db.scheduledJobRunDao().latestSkippedSlotMs(job.id)
        CatchupPlanner.plan(job, lastRunMs = ms(8), nowMs = ms(13), lastSkippedSlotMs = skipped).fireSlotsMs
    }

    @Test
    fun `a run cut off by a reboot is the newest row and its window is still replayed`() = runBlocking {
        val dao = db.scheduledJobRunDao()
        dao.insert(row("skipped_quiet", ms(9)))
        dao.insert(row("cancelled", ms(10)))
        dao.insert(row("process_killed_replay", ms(11)))

        assertEquals(ms(9), dao.latestSkippedSlotMs(job.id))
        assertEquals(listOf(ms(10), ms(11), ms(12), ms(13)), replayed())
    }

    @Test
    fun `a manual run does not hide the windows missed before it`() = runBlocking {
        // A manual run stamps its own time as the slot and leaves lastRunAtMs alone.
        db.scheduledJobRunDao().insert(row("success", slotMs = ms(11, 30)))

        assertNull(db.scheduledJobRunDao().latestSkippedSlotMs(job.id))
        assertEquals(listOf(ms(9), ms(10), ms(11), ms(12), ms(13)), replayed())
    }

    @Test
    fun `every deliberate skip counts, whatever came after it`() = runBlocking {
        val dao = db.scheduledJobRunDao()
        for ((i, outcome) in listOf(
            "skipped_quiet", "skipped_paused", "skipped_catchup", "skipped_cap", "skipped_daily_cap", "concurrent_skip",
        ).withIndex()) {
            dao.deleteAllForJob(job.id)
            dao.insert(row(outcome, ms(10 + i % 2)))
            dao.insert(row("cancelled", ms(12), startedAtMs = ms(12, 5)))
            assertEquals(outcome, ms(10 + i % 2), dao.latestSkippedSlotMs(job.id))
        }
    }
}
