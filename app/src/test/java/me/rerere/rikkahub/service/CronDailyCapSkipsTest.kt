package me.rerere.rikkahub.service

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.ScheduledJobRunEntity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID

/**
 * audit-2026-10-23 3.11 - every skip path records its row with `startedAtMs = now`, and the daily
 * run cap counted ANY row started since midnight. A job that collided with its own running twin a
 * few times therefore burned its whole daily cap without executing anything, then refused to run
 * for the rest of the day.
 *
 * Real in-memory Room, because this is a SQL predicate: the exclusion has to hold in the query, not
 * in a caller's head.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CronDailyCapSkipsTest {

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

    private fun row(jobId: String, outcome: String, startedAtMs: Long) = ScheduledJobRunEntity(
        id = UUID.randomUUID().toString(),
        jobId = jobId,
        mode = "llm",
        scheduledAtMs = startedAtMs,
        startedAtMs = startedAtMs,
        finishedAtMs = startedAtMs,
        outcome = outcome,
        conversationId = null,
        errorMessage = null,
    )

    @Test
    fun `skips do not consume the daily cap`() = runBlocking {
        val dao = db.scheduledJobRunDao()
        val dayStart = 1_000_000L
        dao.insert(row("job1", "concurrent_skip", dayStart + 10))
        dao.insert(row("job1", "skipped_catchup", dayStart + 20))
        dao.insert(row("job1", "skipped_daily_cap", dayStart + 30))
        dao.insert(row("job1", "skipped_quiet", dayStart + 40))
        dao.insert(row("job1", "skipped_paused", dayStart + 50))
        dao.insert(row("job1", "skipped_cap", dayStart + 60))

        assertEquals("no fire actually began", 0, dao.countStartedSince("job1", dayStart))
    }

    @Test
    fun `real fires still consume the cap`() = runBlocking {
        val dao = db.scheduledJobRunDao()
        val dayStart = 1_000_000L
        dao.insert(row("job2", "success", dayStart + 10))
        dao.insert(row("job2", "failed", dayStart + 20))
        dao.insert(row("job2", "concurrent_skip", dayStart + 30))

        assertEquals(
            "a failure and a success both count; the skip does not",
            2,
            dao.countStartedSince("job2", dayStart),
        )
    }

    @Test
    fun `rows before the window are ignored`() = runBlocking {
        val dao = db.scheduledJobRunDao()
        val dayStart = 1_000_000L
        dao.insert(row("job3", "success", dayStart - 1))
        dao.insert(row("job3", "success", dayStart + 1))

        assertEquals(1, dao.countStartedSince("job3", dayStart))
    }
}
