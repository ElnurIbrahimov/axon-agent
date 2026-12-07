package me.rerere.rikkahub.data.db

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * audit-2026-10-23 2.1 - the worker's run tail used to read the job row when the run STARTED and
 * write the whole row back minutes later with `repo.update(job.copy(...))`. Anything the user
 * changed in between (disable, rename, new prompt) was silently reverted, and a disabled job was
 * re-armed. The tail now writes only the columns a run owns, and `enabled` may only go OFF.
 *
 * Runs the real DAO against an in-memory database (same Robolectric harness as
 * MessageNodeDaoRobolectricTest), because the guarantee lives in the SQL.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ScheduledJobRunOutcomeRobolectricTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            AppDatabase::class.java,
        )
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun job(
        id: String = "job-1",
        name: String = "Morning brief",
        prompt: String = "summarise",
        enabled: Boolean = true,
    ) = ScheduledJobEntity(
        id = id,
        name = name,
        prompt = prompt,
        assistantId = "assistant-1",
        scheduleType = "cron",
        cronExpression = "0 9 * * *",
        enabled = enabled,
        createdAtMs = 1_000L,
    )

    @Test
    fun `a disable made during the run survives the tail write`() = runBlocking {
        val dao = db.scheduledJobDao()
        dao.upsert(job())

        // The run is in flight. The user disables the job and renames it.
        dao.update(job(enabled = false, name = "Renamed mid-run"))

        // The tail applies what the run owns.
        dao.applyRunOutcome(id = "job-1", lastRunAtMs = 5_000L, runsSoFar = 1, disable = false)

        val after = dao.getById("job-1")!!
        assertFalse("the run must not turn a disabled job back on", after.enabled)
        assertEquals("a rename during the run must survive", "Renamed mid-run", after.name)
        assertNull("a disabled job must not be re-armed", after.nextRunAtMs)
        assertEquals(5_000L, after.lastRunAtMs)
        assertEquals(1, after.runsSoFar)
    }

    @Test
    fun `a prompt edit made during the run survives the tail write`() = runBlocking {
        val dao = db.scheduledJobDao()
        dao.upsert(job())
        dao.update(job(prompt = "the NEW prompt"))

        dao.applyRunOutcome(id = "job-1", lastRunAtMs = 5_000L, runsSoFar = 1, disable = false)

        assertEquals("the NEW prompt", dao.getById("job-1")!!.prompt)
    }

    @Test
    fun `an exhausted one-shot is disabled by the run itself`() = runBlocking {
        val dao = db.scheduledJobDao()
        dao.upsert(job())

        dao.applyRunOutcome(id = "job-1", lastRunAtMs = 5_000L, runsSoFar = 1, disable = true)

        val after = dao.getById("job-1")!!
        assertFalse("a spent one-shot disables itself", after.enabled)
        assertNull(after.nextRunAtMs)
        assertEquals(1, after.runsSoFar)
    }

    @Test
    fun `an enabled job keeps its next run while the tail applies`() = runBlocking {
        val dao = db.scheduledJobDao()
        dao.upsert(job().copy(nextRunAtMs = 9_000L))

        dao.applyRunOutcome(id = "job-1", lastRunAtMs = 5_000L, runsSoFar = 2, disable = false)

        val after = dao.getById("job-1")!!
        assertTrue(after.enabled)
        assertEquals(9_000L, after.nextRunAtMs)
        assertEquals(2, after.runsSoFar)
    }

    @Test
    fun `a stale full-row write does revert the disable - the reason for the targeted update`() =
        runBlocking {
            // This is the OLD tail, reproduced: a snapshot taken at run start, written back
            // whole at the end. Pinned so a future refactor back to repo.update(snapshot)
            // fails a test instead of silently re-enabling a job the user turned off.
            val dao = db.scheduledJobDao()
            dao.upsert(job())
            dao.update(job(enabled = false, name = "Renamed mid-run"))

            val runStartSnapshot = job() // enabled=true, old name
            dao.update(runStartSnapshot.copy(lastRunAtMs = 5_000L, runsSoFar = 1))

            val after = dao.getById("job-1")!!
            assertTrue("the old full-row write re-enables the job", after.enabled)
            assertEquals("...and reverts the rename", "Morning brief", after.name)
        }

    @Test
    fun `the on-off switch writes only enabled, so a run that just ended keeps its counters`() = runBlocking {
        val dao = db.scheduledJobDao()
        dao.upsert(job().copy(nextRunAtMs = 9_000L))

        // The screen showed the row, then the run ended and wrote its counters, then he flipped
        // the switch. A whole-row write of the row he saw would put lastRunAtMs and runsSoFar back.
        dao.applyRunOutcome(id = "job-1", lastRunAtMs = 5_000L, runsSoFar = 3, disable = false)
        dao.setEnabled("job-1", false)

        val off = dao.getById("job-1")!!
        assertFalse(off.enabled)
        assertEquals(5_000L, off.lastRunAtMs)
        assertEquals(3, off.runsSoFar)
        assertEquals("Morning brief", off.name)
        assertEquals("summarise", off.prompt)

        dao.setEnabled("job-1", true)
        val on = dao.getById("job-1")!!
        assertTrue(on.enabled)
        assertEquals(5_000L, on.lastRunAtMs)
        assertEquals(3, on.runsSoFar)
    }

    @Test
    fun `setNextRunAtMs touches no user-editable field`() = runBlocking {
        val dao = db.scheduledJobDao()
        dao.upsert(job())
        dao.update(job(name = "User renamed", prompt = "User prompt"))

        dao.setNextRunAtMs("job-1", 42_000L)

        val after = dao.getById("job-1")!!
        assertEquals(42_000L, after.nextRunAtMs)
        assertEquals("User renamed", after.name)
        assertEquals("User prompt", after.prompt)
        assertTrue(after.enabled)
    }
}
